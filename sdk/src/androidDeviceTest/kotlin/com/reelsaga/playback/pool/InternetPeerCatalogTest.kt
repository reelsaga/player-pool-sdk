package com.reelsaga.playback.pool

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.test.ext.junit.runners.AndroidJUnit4
import `in`.reelsaga.delivery.ContentDeliverySdk
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

@UnstableApi
@RunWith(AndroidJUnit4::class)
class InternetPeerCatalogTest {
    @Test
    fun distinctPublisherUrlsCanShareTheSameVerifiedSegment() {
        val reelSaga = parsePeerGrant(catalog(reelPlaylist, reelSegment), reelPlaylist, now)
        val movi = parsePeerGrant(catalog(moviPlaylist, moviSegment), moviPlaylist, now)
        assertEquals(reelSaga.segments.single().key, movi.segments.single().key)
        assertEquals(null, reelSaga.descriptor.resolve(moviSegment, 0, -1))
        assertEquals(reelSaga.segments.single(), reelSaga.descriptor.resolve(reelSegment, 0, -1)?.segment)
    }

    @Test
    fun acceptsABoundedPublisherPeerTimeout() {
        val payload = catalog(reelPlaylist, reelSegment)
        assertEquals(2_000L, parsePeerGrant(payload, reelPlaylist, now).peerTimeoutMillis)
        payload.put("peerTimeoutMillis", 5_000)
        assertEquals(5_000L, parsePeerGrant(payload, reelPlaylist, now).peerTimeoutMillis)
        payload.put("peerTimeoutMillis", 5_001)
        assertThrows(IllegalArgumentException::class.java) { parsePeerGrant(payload, reelPlaylist, now) }
    }

    @Test
    fun seedPermissionIsExplicitAndIndependentOfPeerDownloads() {
        val payload = catalog(reelPlaylist, reelSegment)
        val receive = parsePeerGrant(payload, reelPlaylist, now)
        assertEquals(true, receive.allowDownloads)
        assertEquals(false, receive.allowSeeding)
        payload.put("allowDownloads", false)
        assertThrows(IllegalArgumentException::class.java) { parsePeerGrant(payload, reelPlaylist, now) }
        payload.put("allowSeeding", true)
        val seed = parsePeerGrant(payload, reelPlaylist, now)
        assertEquals(false, seed.allowDownloads)
        assertEquals(true, seed.allowSeeding)
    }

    @Test
    fun rejectsWrongPlaylistExpiredGrantCleartextAndMissingTurn() {
        assertThrows(IllegalArgumentException::class.java) {
            parsePeerGrant(catalog(reelPlaylist, reelSegment), moviPlaylist, now)
        }
        assertThrows(IllegalArgumentException::class.java) {
            parsePeerGrant(catalog(reelPlaylist, reelSegment).put("expiresAtMillis", now), reelPlaylist, now)
        }
        assertThrows(IllegalArgumentException::class.java) {
            parsePeerGrant(catalog(reelPlaylist, reelSegment).put("clearHls", false), reelPlaylist, now)
        }
        assertThrows(IllegalArgumentException::class.java) {
            parsePeerGrant(
                catalog(reelPlaylist, reelSegment).put("signalingOrigin", "http://signal.example"),
                reelPlaylist,
                now,
            )
        }
        val noTurn = catalog(reelPlaylist, reelSegment)
        noTurn.getJSONObject("ice").put("urls", JSONArray().put("stun:ice.example"))
        assertThrows(IllegalArgumentException::class.java) { parsePeerGrant(noTurn, reelPlaylist, now) }
    }

    @Test
    fun unavailableOrRevokedGrantUsesTheAuthorizedOrigin() {
        val grant = parsePeerGrant(catalog(reelPlaylist, reelSegment), reelPlaylist, now)
        val engine = ContentDeliverySdk(authorization = { _, _ -> null })
        val rejected = engine.openSession(grant.descriptor)
        val bytes = byteArrayOf(1, 2, 3)
        val origin = DataSource.Factory { ByteArrayDataSource(bytes) }
        try {
            listOf(null, rejected).forEach { session ->
                val source = ActivePeerDataSource(origin) { session }
                try {
                    val target = ByteArray(bytes.size)
                    assertEquals(bytes.size.toLong(), source.open(DataSpec(Uri.parse(reelSegment))))
                    assertEquals(bytes.size, source.read(target, 0, target.size))
                    assertArrayEquals(bytes, target)
                } finally {
                    source.close()
                }
            }
        } finally {
            rejected.close()
            engine.close()
        }
    }

    private fun catalog(playlist: String, segment: String) = JSONObject()
        .put("version", 1)
        .put("clearHls", true)
        .put("playlistUrl", playlist)
        .put("expiresAtMillis", now + 60_000)
        .put("signalingOrigin", "https://signal.example")
        .put("signalingToken", "test-token")
        .put("originCostPerGiB", 0.08)
        .put("ice", JSONObject()
            .put("urls", JSONArray().put("stun:ice.example").put("turns:ice.example"))
            .put("username", "test")
            .put("credential", "test")
            .put("estimatedRelayCostPerGiB", 0.01))
        .put("identity", JSONObject()
            .put("asset", "a1")
            .put("version", "v1")
            .put("namespace", "shared-library"))
        .put("segments", JSONArray().put(JSONObject()
            .put("url", segment)
            .put("rendition", "1080p-hevc")
            .put("id", "1")
            .put("offset", 0)
            .put("length", 3)
            .put("wholeObject", true)
            .put("sha256", "a".repeat(64))))

    private val now = 1_780_000_000_000L
    private val reelPlaylist = "https://reel.example/video/index.m3u8?scope=reel"
    private val moviPlaylist = "https://movi.example/video/stream.m3u8?scope=movi"
    private val reelSegment = "https://reel.example/video/1.ts?scope=reel"
    private val moviSegment = "https://movi.example/video/1.ts?scope=movi"
}
