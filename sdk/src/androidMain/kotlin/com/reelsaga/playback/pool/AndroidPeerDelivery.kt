package com.reelsaga.playback.pool

/** Optional receive-only peer playback using a publisher's authenticated catalog endpoint. */
public class AndroidPeerDelivery(
    public val catalogEndpoint: String,
    /** Return the host session bearer, or null for the publisher's anonymous public catalog. */
    public val authorizationToken: () -> String? = { null },
    /** Callbacks must be thread-safe and nonblocking. */
    public val hasDownloadConsent: () -> Boolean,
    public val onVerifiedPeerSegment: (PeerSegmentTransfer) -> Unit = {},
) {
    init {
        requireHttpsUrl(catalogEndpoint).also {
            require(it.rawQuery == null && !it.rawPath.isNullOrEmpty())
        }
    }
}

/** Aggregate attribution for one verified load. The event excludes URLs, credentials and peer addresses. */
public data class PeerSegmentTransfer(public val bytes: Long, public val relayed: Boolean)
