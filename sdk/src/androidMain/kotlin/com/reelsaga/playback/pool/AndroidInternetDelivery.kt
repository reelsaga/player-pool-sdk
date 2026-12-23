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
            if (attempt != null || !consented()) return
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
            @Volatile private var expiresAtMillis = 0L
            var job: Job? = null

            fun activeSession(): DeliverySession? = session?.takeIf {
                System.currentTimeMillis() < expiresAtMillis && authorized() && unmetered()
            }

            private fun authorized(): Boolean = attempt === this && consented() &&
                runCatching { config.authorizationToken() == token }.getOrDefault(false)

            suspend fun run(player: ExoPlayer) {
                while (authorized() && !unmetered()) delay(500)
                if (!authorized()) return
                val grant = catalog.load(item, token) ?: return
                if (!authorized() || System.currentTimeMillis() >= grant.expiresAtMillis) return
                expiresAtMillis = grant.expiresAtMillis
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
                        if (action == TransferAction.DOWNLOAD && segment in grant.segments &&
                            authorized() && unmetered() && System.currentTimeMillis() < expiry
                        ) Entitlement(expiry, peersAllowed = true) else null
                    },
                    descriptor = grant.descriptor,
                    approvedPlaylists = setOf(item.url),
                    configuration = Configuration(
                        DeliveryPolicy(
                            peerDownloads = true,
                            allowedNamespaces = grant.segments.map { it.identity.namespace }.toSet(),
                            peerTimeoutMillis = 2_000,
                            originEstimatedCostPerGiB = grant.originCostPerGiB,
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
                    playbackContext = { playbackContext(player, expiry) },
                ).use { delivery ->
                    val grantedSession = checkNotNull(delivery.sessionFor(item.url))
                    try {
                        while (authorized() && System.currentTimeMillis() < expiry) {
                            withContext(Dispatchers.Main.immediate) { delivery.play(item) }
                            session = grantedSession
                            delay(250)
                        }
                    } finally {
                        session = null
                    }
                }
            }
        }
    }

    private fun consented(): Boolean = runCatching { config.hasDownloadConsent() }.getOrDefault(false)

    private fun unmetered(): Boolean = try {
        val manager = network
        val capabilities = manager?.getNetworkCapabilities(manager.activeNetwork)
        capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    } catch (_: SecurityException) {
        false
    }

    private fun playbackContext(player: ExoPlayer, deadline: Long): PlaybackContext {
        val memory = ActivityManager.MemoryInfo()
        activity?.getMemoryInfo(memory)
        return PlaybackContext(
            foreground = true,
            unmetered = unmetered(),
            batteryPercent = battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1,
            thermallyConstrained = Build.VERSION.SDK_INT >= 29 &&
                (power?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE) >= PowerManager.THERMAL_STATUS_SEVERE,
            lowMemory = activity == null || activity.isLowRamDevice || memory.lowMemory,
            bufferedMillis = player.totalBufferedDuration.coerceAtLeast(0),
            estimatedBitsPerSecond = bandwidth.bitrateEstimate,
            deadlineMillis = deadline,
        )
    }
}
