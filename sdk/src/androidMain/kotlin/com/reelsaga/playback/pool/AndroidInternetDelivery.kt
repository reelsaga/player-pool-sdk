package com.reelsaga.playback.pool

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import `in`.reelsaga.delivery.Configuration
import `in`.reelsaga.delivery.DeliveryPolicy
import `in`.reelsaga.delivery.DeliverySession
import `in`.reelsaga.delivery.DeliverySource
import `in`.reelsaga.delivery.Entitlement
import `in`.reelsaga.delivery.PlaybackContext
import `in`.reelsaga.delivery.TransferAction
import `in`.reelsaga.delivery.WebRtcPeerTransport
import `in`.reelsaga.delivery.webrtc.AndroidRtcDriver
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@UnstableApi
internal class AndroidInternetDelivery(
    private val context: Context,
    private val config: AndroidPeerDelivery,
) : AutoCloseable {
    private val catalog = AndroidPeerCatalog(config.catalogEndpoint)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val network = context.getSystemService(ConnectivityManager::class.java)
    private val activity = context.getSystemService(ActivityManager::class.java)
    private val battery = context.getSystemService(BatteryManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val bandwidth = DefaultBandwidthMeter.getSingletonInstance(context)

    fun media(item: PlaybackItem): Media? {
        val eligible = item.format == PlaybackFormat.HLS && runCatching { requireHttpsUrl(item.url) }.isSuccess
        return if (eligible) Media(item) else null
    }

    override fun close() {
        scope.cancel()
        catalog.close()
    }

    inner class Media(private val item: PlaybackItem) {
        @Volatile private var attempt: Attempt? = null

        fun source(upstream: DataSource.Factory): DataSource.Factory = DataSource.Factory {
            ActivePeerDataSource(upstream) { attempt?.activeSession() }
        }

        fun play(player: ExoPlayer) {
            if (attempt != null || !(downloadConsent() || uploadConsent())) return
            val token = try { config.authorizationToken() } catch (_: Exception) { return }
            if (token != null && !isBearerToken(token)) return
            val current = Attempt(token)
            attempt = current
            current.job = scope.launch {
                try {
                    current.run(player)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // Continue along the original authorized Media3 path.
                } catch (_: LinkageError) {
                    // Native WebRTC can be unavailable on a device architecture.
                } finally {
                    current.session = null
                    current.granted = null
                }
            }
        }

        fun pause() {
            val current = attempt ?: return
            attempt = null
            current.session?.updatePlayback(PlaybackContext())
            current.job?.cancel()
        }

        private inner class Attempt(private val token: String?) {
            @Volatile var session: DeliverySession? = null
            @Volatile var granted: InternetPeerGrant? = null
            var job: Job? = null

            fun activeSession(): DeliverySession? {
                val grant = granted ?: return null
                val access = networkAccess()
                return session?.takeIf {
                    System.currentTimeMillis() < grant.expiresAtMillis && authorized() &&
                        ((grant.allowDownloads && mayDownload(access)) || (grant.allowSeeding && mayUpload(access)))
                }
            }

            private fun authorized(): Boolean = attempt === this && (downloadConsent() || uploadConsent()) &&
                runCatching { config.authorizationToken() == token }.getOrDefault(false)

            private fun networkAllowed(): Boolean = networkAccess().let { access ->
                mayDownload(access) || mayUpload(access)
            }

            suspend fun run(player: ExoPlayer) {
                while (authorized() && !networkAllowed()) delay(500)
                if (!authorized()) return
                val grant = catalog.load(item, token) ?: return
                if (!authorized() || System.currentTimeMillis() >= grant.expiresAtMillis) return
                val access = networkAccess()
                if (!(grant.allowDownloads && mayDownload(access)) && !(grant.allowSeeding && mayUpload(access))) return
                granted = grant
                val driver = AndroidRtcDriver(context)
                try {
                    val transport = WebRtcPeerTransport(grant.signalingOrigin, { grant.signalingToken }, driver, grant.ice)
                    try {
                        useGrant(grant, transport, player)
                    } finally {
                        transport.close()
                    }
                } finally {
                    driver.close()
                }
            }

            private suspend fun useGrant(grant: InternetPeerGrant, transport: WebRtcPeerTransport, player: ExoPlayer) {
                val expiry = grant.expiresAtMillis
                AndroidPoolDelivery(
                    authorization = { segment, action ->
                        val access = networkAccess()
                        val download = grant.allowDownloads && mayDownload(access)
                        val upload = grant.allowSeeding && mayUpload(access)
                        if (segment !in grant.segments || !authorized() || System.currentTimeMillis() >= expiry) {
                            null
                        } else when (action) {
                            TransferAction.DOWNLOAD -> if (download || upload) Entitlement(expiry, download) else null
                            TransferAction.UPLOAD -> if (upload) Entitlement(expiry, peersAllowed = true) else null
                        }
                    },
                    descriptor = grant.descriptor,
                    approvedPlaylists = setOf(item.url),
                    configuration = Configuration(
                        DeliveryPolicy(
                            peerDownloads = grant.allowDownloads,
                            peerUploads = grant.allowSeeding && config.seeding != null,
                            allowedNamespaces = grant.segments.map { it.identity.namespace }.toSet(),
                            peerTimeoutMillis = grant.peerTimeoutMillis,
                            originEstimatedCostPerGiB = grant.originCostPerGiB,
                            sessionUploadBytes = config.seeding?.maxSessionUploadBytes ?: 0,
                            uploadBytesPerSecond = 4 * 1024 * 1024,
                        ),
                        expiry,
                    ),
                    transport = transport,
                    telemetry = { event ->
                        if (event.source == DeliverySource.PEER_DIRECT || event.source == DeliverySource.PEER_RELAY) {
                            runCatching {
                                config.onVerifiedPeerSegment(
                                    PeerSegmentTransfer(event.usefulBytes, event.source == DeliverySource.PEER_RELAY),
                                )
                            }
                        }
                    },
                    playbackContext = { playbackContext(player, grant) },
                ).use { delivery ->
                    val grantedSession = checkNotNull(delivery.sessionFor(item.url))
                    var reportedUploadBytes = 0L
                    try {
                        while (authorized() && System.currentTimeMillis() < expiry) {
                            withContext(Dispatchers.Main.immediate) { delivery.play(item) }
                            session = grantedSession
                            val uploaded = delivery.metrics().uploadBytes
                            if (uploaded > reportedUploadBytes) {
                                reportedUploadBytes = uploaded
                                runCatching { config.seeding?.onUploadedBytes?.invoke(uploaded) }
                            }
                            delay(250)
                        }
                    } finally {
                        session = null
                    }
                }
            }
        }
    }

    private fun downloadConsent(): Boolean = runCatching { config.hasDownloadConsent() }.getOrDefault(false)

    private fun uploadConsent(): Boolean = runCatching { config.seeding?.hasUploadConsent?.invoke() == true }
        .getOrDefault(false)

    private fun mayDownload(access: NetworkAccess): Boolean = access == NetworkAccess.UNMETERED && downloadConsent()

    private fun mayUpload(access: NetworkAccess): Boolean = uploadConsent() && when (access) {
        NetworkAccess.UNAVAILABLE -> false
        NetworkAccess.UNMETERED -> true
        NetworkAccess.METERED -> runCatching { config.seeding?.hasMeteredUploadConsent?.invoke() == true }
            .getOrDefault(false)
    }

    private enum class NetworkAccess { UNAVAILABLE, UNMETERED, METERED }

    private fun networkAccess(): NetworkAccess = try {
        val manager = network
        val capabilities = manager?.getNetworkCapabilities(manager.activeNetwork)
        when {
            capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) != true -> NetworkAccess.UNAVAILABLE
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) -> NetworkAccess.UNMETERED
            else -> NetworkAccess.METERED
        }
    } catch (_: SecurityException) {
        NetworkAccess.UNAVAILABLE
    }

    private fun playbackContext(player: ExoPlayer, grant: InternetPeerGrant): PlaybackContext {
        val memory = ActivityManager.MemoryInfo()
        activity?.getMemoryInfo(memory)
        val access = networkAccess()
        val seed = grant.allowSeeding && mayUpload(access)
        return PlaybackContext(
            foreground = true,
            // The core network gate is shared. Peer download authorization still checks the actual network.
            unmetered = access == NetworkAccess.UNMETERED || seed,
            uploadConsent = seed,
            batteryPercent = battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1,
            thermallyConstrained = Build.VERSION.SDK_INT >= 29 &&
                (power?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE) >= PowerManager.THERMAL_STATUS_SEVERE,
            lowMemory = activity == null || activity.isLowRamDevice || memory.lowMemory,
            bufferedMillis = player.totalBufferedDuration.coerceAtLeast(0),
            estimatedBitsPerSecond = bandwidth.bitrateEstimate,
            deadlineMillis = grant.expiresAtMillis,
        )
    }
}
