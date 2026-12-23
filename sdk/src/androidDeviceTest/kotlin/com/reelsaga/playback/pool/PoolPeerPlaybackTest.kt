package com.reelsaga.playback.pool

import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import `in`.reelsaga.delivery.Configuration
import `in`.reelsaga.delivery.ContentDescriptor
import `in`.reelsaga.delivery.ContentIdentity
import `in`.reelsaga.delivery.DeliveryPolicy
import `in`.reelsaga.delivery.DeliverySource
import `in`.reelsaga.delivery.Entitlement
import `in`.reelsaga.delivery.PlaybackContext
import `in`.reelsaga.delivery.RtcIceConfiguration
import `in`.reelsaga.delivery.RtcIcePolicy
import `in`.reelsaga.delivery.Segment
import `in`.reelsaga.delivery.SegmentRoute
import `in`.reelsaga.delivery.TransferAction
import `in`.reelsaga.delivery.WebRtcPeerTransport
import `in`.reelsaga.delivery.webrtc.AndroidRtcDriver
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@UnstableApi
@RunWith(AndroidJUnit4::class)
class PoolPeerPlaybackTest {
    @Test
    fun poolRendersVerifiedPeerBytesAndSeedsVerifiedOriginBytes() = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("rtc") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        if (Build.VERSION.SDK_INT >= 37) {
            assertEquals(
                "The local peer fixture requires Android's debug local network grant",
                PackageManager.PERMISSION_GRANTED,
                context.checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK"),
            )
        }
        val port = requireNotNull(arguments.getString("originPort")).toInt()
        require(port in 1..65535)
        val baseUrl = "http://127.0.0.1:$port"
        val catalog = withContext(Dispatchers.IO) {
            connect("$baseUrl/catalog?consumer=android") { connection ->
                JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            }
        }
        val seedRoute = route(catalog, baseUrl, "pattern/seg_high_000.m4s")
        val receiveRoute = route(catalog, baseUrl, "motion/seg_high_001.m4s")
        assertEquals(403, withContext(Dispatchers.IO) { connect(receiveRoute.url) { it.responseCode } })
        val relay = arguments.getString("relay") == "true"
        val icePolicy = when (arguments.getString("policy")) {
            "relay" -> RtcIcePolicy.RELAY_ONLY
            "auto" -> RtcIcePolicy.PREFER_DIRECT
            else -> RtcIcePolicy.DIRECT
        }
        val iceUrl = requireNotNull(arguments.getString("iceUrl"))
        require(iceUrl.startsWith("stun:10.0.2.2:") || iceUrl.startsWith("turn:10.0.2.2:"))
        val expectsTurn = icePolicy != RtcIcePolicy.DIRECT
        val credential = catalog.getString("credential")
        val trackerPort = catalog.getInt("trackerPort")
        require(trackerPort in 1..65535)
        val driver = AndroidRtcDriver(context)
        val rtc = WebRtcPeerTransport(
            "http://127.0.0.1:$trackerPort",
            { credential },
            driver,
            RtcIceConfiguration(
                urls = listOf(iceUrl),
                policy = icePolicy,
                username = if (expectsTurn) "fixture" else "",
                credential = if (expectsTurn) requireNotNull(arguments.getString("turnPassword")) else "",
                estimatedRelayCostPerGiB = 0.01,
            ),
            allowDevelopmentHttp = true,
        )
        val expiry = System.currentTimeMillis() + 120_000L
        val expectedSource = if (relay) DeliverySource.PEER_RELAY else DeliverySource.PEER_DIRECT
        val receiveAuthorizations = AtomicInteger()
        val items = listOf("pattern", "motion").map { name ->
            PlaybackItem(name, "$baseUrl/media/$name/high.m3u8?consumer=android", PlaybackFormat.HLS)
        }
        val delivery = AndroidPoolDelivery(
            authorization = { segment, action ->
                if (action == TransferAction.DOWNLOAD && segment == receiveRoute.segment) {
                    receiveAuthorizations.incrementAndGet()
                }
                val allowed = when (action) {
                    TransferAction.DOWNLOAD -> segment == seedRoute.segment || segment == receiveRoute.segment
                    TransferAction.UPLOAD -> segment == seedRoute.segment
                }
                val peersAllowed = action == TransferAction.UPLOAD || segment == receiveRoute.segment
                Entitlement(expiry, peersAllowed).takeIf { allowed && System.currentTimeMillis() < expiry }
            },
            descriptor = ContentDescriptor(listOf(seedRoute, receiveRoute)),
            approvedPlaylists = items.map { it.url }.toSet(),
            configuration = Configuration(
                DeliveryPolicy(
                    peerDownloads = true,
                    peerUploads = true,
                    allowedNamespaces = setOf("demo.clear"),
                    peerTimeoutMillis = 5_000,
                ),
                expiry,
            ),
            transport = rtc,
            playbackContext = {
                PlaybackContext(
                    foreground = true,
                    unmetered = true,
                    uploadConsent = true,
                    bufferedMillis = 10_000,
                    estimatedBitsPerSecond = 8_000_000,
                    deadlineMillis = expiry,
                )
            },
        )
        var scenario: ActivityScenario<PlaybackFixtureActivity>? = null
        var pool: PlayerPool? = null
        var session: PlaybackSession? = null
        var observedPlayer: androidx.media3.exoplayer.ExoPlayer? = null
        var binding: PlaybackSurfaceBinding? = null
        val rendered = AtomicInteger(0)
        val renderingListener = object : Player.Listener {
            override fun onRenderedFirstFrame() { rendered.incrementAndGet() }
        }
        try {
            scenario = ActivityScenario.launch(PlaybackFixtureActivity::class.java)
            scenario.onActivity { activity ->
                val host = PlayerView(activity).apply { useController = false }
                activity.setContentView(host)
                val created = createAndroidPlayerPool(
                    activity.applicationContext, 2, AndroidPlaybackSources(), delivery = delivery
                )
                pool = created
                val playback = created.openSession()
                session = playback
                playback.submit(items, 0)
                playback.setVisible(true)
                created.setForeground(true)
                observedPlayer = playback.currentAndroidPlayer()?.also { it.addListener(renderingListener) }
                binding = playback.attachVideoPlayer { host.player = it }
                playback.play()
            }
            val playback = requireNotNull(session)
            val seedPosition = awaitPlayback(playback, delivery, rendered, receiveAuthorizations, "origin playback") {
                it >= 500 && rendered.get() > 0 && delivery.metrics().cdnBytes == seedRoute.segment.length.toLong()
            }
            instrumentation.sendStatus(0, Bundle().apply {
                putString("seedEvidence", "POOL_ORIGIN_PASS position_ms=$seedPosition")
            })
            scenario.onActivity {
                observedPlayer?.removeListener(renderingListener)
                rendered.set(0)
                playback.select(1)
                observedPlayer = playback.currentAndroidPlayer()?.also { it.addListener(renderingListener) }
            }
            val position = awaitPlayback(playback, delivery, rendered, receiveAuthorizations, "peer transfer and playback") {
                it >= 2_500 && rendered.get() > 0 && delivery.metrics().uploadBytes == seedRoute.segment.length.toLong()
            }
            val metrics = delivery.metrics()
            val received = if (relay) metrics.relayedPeerBytes else metrics.directPeerBytes
            assertEquals(receiveRoute.segment.length.toLong(), received)
            assertEquals(seedRoute.segment.length.toLong(), metrics.uploadBytes)
            assertTrue(metrics.cdnBytes > 0)
            instrumentation.sendStatus(0, Bundle().apply {
                putString("rtcEvidence", "ANDROID_RTC_PASS relay=$relay received=$received uploaded=${metrics.uploadBytes}")
                putString("playbackEvidence", "POOL_PLAYBACK_PASS position_ms=$position source=$expectedSource")
            })
        } finally {
            scenario?.use { opened ->
                opened.onActivity {
                    observedPlayer?.removeListener(renderingListener)
                    binding?.close()
                    pool?.close()
                }
            }
            if (pool == null) delivery.close()
            driver.close()
        }
    }

    private suspend fun awaitPlayback(
        playback: PlaybackSession,
        delivery: AndroidPoolDelivery,
        rendered: AtomicInteger,
        receiveAuthorizations: AtomicInteger,
        phase: String,
        ready: (Long) -> Boolean,
    ): Long {
        val position = withTimeoutOrNull(30_000) {
            var current = readPosition(playback)
            while (!ready(current)) {
                delay(100)
                current = readPosition(playback)
            }
            current
        }
        if (position != null) return position
        val current = readPosition(playback)
        val metrics = delivery.metrics()
        error("$phase timed out at ${current}ms with ${rendered.get()} first frames, " +
            "origin=${metrics.cdnBytes}, direct=${metrics.directPeerBytes}, " +
            "relay=${metrics.relayedPeerBytes}, uploaded=${metrics.uploadBytes}, " +
            "receiveAuthorizations=${receiveAuthorizations.get()}")
    }

    private fun readPosition(playback: PlaybackSession): Long {
        var result: Result<Long>? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            result = runCatching {
                val player = requireNotNull(playback.currentAndroidPlayer())
                check(player.playerError == null) { "Pool Media3 error ${player.playerError?.errorCodeName}" }
                player.currentPosition
            }
        }
        return checkNotNull(result).getOrThrow()
    }

    private fun route(catalog: JSONObject, base: String, path: String): SegmentRoute {
        val assets = catalog.getJSONArray("assets")
        val asset = (0 until assets.length()).asSequence().map(assets::getJSONObject)
            .first { it.getString("path") == path }
        val identity = asset.getJSONObject("identity")
        val content = ContentIdentity(
            identity.getString("asset"), identity.getString("version"),
            identity.getString("rendition"), identity.getString("namespace"),
        )
        return SegmentRoute(
            "$base/media/$path?consumer=android",
            Segment(content, asset.getString("id"), asset.getLong("offset"), asset.getInt("length"), asset.getString("sha256")),
            shareable = true,
        )
    }

    private fun <T> connect(url: String, block: (HttpURLConnection) -> T): T {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 2_000
        connection.readTimeout = 2_000
        return try {
            block(connection)
        } finally {
            connection.disconnect()
        }
    }
}

class PlaybackFixtureActivity : Activity()
