package com.reelsaga.playback.pool

import `in`.reelsaga.delivery.ContentDescriptor
import `in`.reelsaga.delivery.ContentIdentity
import `in`.reelsaga.delivery.RtcIceConfiguration
import `in`.reelsaga.delivery.RtcIcePolicy
import `in`.reelsaga.delivery.Segment
import `in`.reelsaga.delivery.SegmentRoute
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.utils.io.readRemaining
import java.net.URI
import kotlinx.io.readByteArray
import org.json.JSONObject

internal class AndroidPeerCatalog(private val endpoint: String) : AutoCloseable {
    private val client = HttpClient(OkHttp) {
        followRedirects = false
        install(HttpTimeout) {
            requestTimeoutMillis = 2_500
            connectTimeoutMillis = 1_500
            socketTimeoutMillis = 1_500
        }
    }

    suspend fun load(item: PlaybackItem, token: String?): InternetPeerGrant? =
        client.preparePost(endpoint) {
            token?.let { bearerAuth(it) }
            contentType(ContentType.Application.Json)
            setBody(JSONObject().put("version", 1).put("playlistUrl", item.url).toString())
        }.execute { response ->
            if (response.status != HttpStatusCode.OK) return@execute null
            val bytes = response.bodyAsChannel().readRemaining(MAX_CATALOG_BYTES + 1L).readByteArray()
            require(bytes.size <= MAX_CATALOG_BYTES)
            parsePeerGrant(JSONObject(bytes.decodeToString()), item.url, System.currentTimeMillis())
        }

    override fun close() = client.close()
}

internal class InternetPeerGrant(
    val descriptor: ContentDescriptor,
    val segments: Set<Segment>,
    val expiresAtMillis: Long,
    val signalingOrigin: String,
    val signalingToken: String,
    val ice: RtcIceConfiguration,
    val originCostPerGiB: Double,
    val peerTimeoutMillis: Long,
    val allowDownloads: Boolean,
    val allowSeeding: Boolean,
)

internal fun parsePeerGrant(json: JSONObject, playlistUrl: String, now: Long): InternetPeerGrant {
    require(json.getInt("version") == 1 && json.getBoolean("clearHls"))
    require(json.getString("playlistUrl") == playlistUrl)
    requireHttpsUrl(playlistUrl)
    val expiry = json.getLong("expiresAtMillis")
    require(expiry in (now + 1)..(now + 300_000))

    val signalingOrigin = json.getString("signalingOrigin")
    requireHttpsUrl(signalingOrigin).also {
        require(it.rawQuery == null && it.rawPath in setOf("", "/"))
    }
    val signalingToken = json.getString("signalingToken")
    require(signalingToken.length <= 1_024 && isBearerToken(signalingToken))

    val ice = json.getJSONObject("ice")
    val urls = ice.getJSONArray("urls")
    require(urls.length() in 1..4)
    val iceConfig = RtcIceConfiguration(
        urls = (0 until urls.length()).map(urls::getString),
        policy = RtcIcePolicy.PREFER_DIRECT,
        username = ice.getString("username").also { require(it.length in 1..512) },
        credential = ice.getString("credential").also { require(it.length in 1..512) },
        estimatedRelayCostPerGiB = ice.getDouble("estimatedRelayCostPerGiB"),
    )
    val originCost = json.getDouble("originCostPerGiB")
    require(originCost.isFinite() && originCost > 0)
    val peerTimeoutMillis = if (json.has("peerTimeoutMillis")) json.getLong("peerTimeoutMillis") else 2_000L
    require(peerTimeoutMillis in 25..5_000)
    val allowDownloads = !json.has("allowDownloads") || json.getBoolean("allowDownloads")
    val allowSeeding = json.has("allowSeeding") && json.getBoolean("allowSeeding")
    require(allowDownloads || allowSeeding)

    val identity = json.getJSONObject("identity")
    val entries = json.getJSONArray("segments")
    require(entries.length() in 1..2_048)
    val routes = (0 until entries.length()).map { index ->
        val entry = entries.getJSONObject(index)
        val url = entry.getString("url")
        requireHttpsUrl(url)
        require(url != playlistUrl)
        val segment = Segment(
            ContentIdentity(
                asset = identity.getString("asset"),
                version = identity.getString("version"),
                rendition = entry.getString("rendition"),
                namespace = identity.getString("namespace"),
            ),
            id = entry.getString("id"),
            offset = entry.getLong("offset"),
            length = entry.getInt("length"),
            sha256 = entry.getString("sha256"),
        )
        SegmentRoute(url, segment, wholeObject = entry.getBoolean("wholeObject"), shareable = true)
    }
    return InternetPeerGrant(
        ContentDescriptor(routes), routes.map { it.segment }.toSet(), expiry,
        signalingOrigin, signalingToken, iceConfig, originCost, peerTimeoutMillis, allowDownloads, allowSeeding,
    )
}

internal fun requireHttpsUrl(url: String): URI {
    require(url.length in 1..8_192)
    return URI(url).also {
        require(it.scheme == "https" && !it.host.isNullOrBlank() && it.rawUserInfo == null &&
            it.rawFragment == null && (it.port == -1 || it.port in 1..65_535))
    }
}

internal fun isBearerToken(token: String): Boolean = token.length in 1..4_096 && bearerPattern.matches(token)
private val bearerPattern = Regex("[a-zA-Z0-9._~+/-]+=*")
private const val MAX_CATALOG_BYTES = 1_048_576
