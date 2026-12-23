package com.reelsaga.playback.pool

import `in`.reelsaga.delivery.AuthorizationProvider
import `in`.reelsaga.delivery.Configuration
import `in`.reelsaga.delivery.ContentDeliverySdk
import `in`.reelsaga.delivery.ContentDescriptor
import `in`.reelsaga.delivery.DeliverySession
import `in`.reelsaga.delivery.PeerTransport
import `in`.reelsaga.delivery.PlaybackContext
import `in`.reelsaga.delivery.TelemetryProvider
import `in`.reelsaga.delivery.WebRtcPeerTransport

/** Own the delivery engine and its session for one pool with a trusted catalog. */
internal class AndroidPoolDelivery(
    authorization: AuthorizationProvider,
    descriptor: ContentDescriptor,
    approvedPlaylists: Set<String>,
    configuration: Configuration,
    private val transport: PeerTransport? = null,
    telemetry: TelemetryProvider? = null,
    private val closeDriver: () -> Unit = {},
    private val playbackContext: (PlaybackItem) -> PlaybackContext,
) : AutoCloseable {
    private val playlists = approvedPlaylists.toSet()
    private val engine = ContentDeliverySdk(authorization = authorization, peers = transport, telemetry = telemetry).apply {
        configure(configuration)
    }
    private val session = engine.openSession(descriptor)
    private val seeding = (transport as? WebRtcPeerTransport)
        ?.takeIf { configuration.policy.peerUploads }
        ?.seed(session)

    fun sessionFor(url: String): DeliverySession? = session.takeIf { url in playlists }

    fun play(item: PlaybackItem) {
        session.updatePlayback(playbackContext(item))
    }

    fun metrics() = engine.metrics()

    override fun close() {
        session.updatePlayback(PlaybackContext())
        seeding?.close()
        session.close()
        engine.close()
        try {
            (transport as? WebRtcPeerTransport)?.close()
        } finally {
            closeDriver()
        }
    }
}
