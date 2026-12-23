package com.reelsaga.playback.pool

/** Optional peer playback using a publisher's authenticated catalog endpoint. */
public class AndroidPeerDelivery(
    public val catalogEndpoint: String,
    /** Return the host session bearer, or null for the publisher's anonymous public catalog. */
    public val authorizationToken: () -> String? = { null },
    /** Callbacks must be thread-safe and nonblocking. */
    public val hasDownloadConsent: () -> Boolean,
    public val onVerifiedPeerSegment: (PeerSegmentTransfer) -> Unit = {},
    public val seeding: AndroidPeerSeeding?,
) {
    public constructor(
        catalogEndpoint: String,
        authorizationToken: () -> String? = { null },
        hasDownloadConsent: () -> Boolean,
        onVerifiedPeerSegment: (PeerSegmentTransfer) -> Unit = {},
    ) : this(catalogEndpoint, authorizationToken, hasDownloadConsent, onVerifiedPeerSegment, null)

    init {
        requireHttpsUrl(catalogEndpoint).also {
            require(it.rawQuery == null && !it.rawPath.isNullOrEmpty())
        }
    }
}

/** Allow an active pool to share verified segments when both the user and publisher allow it. */
public class AndroidPeerSeeding(
    public val hasUploadConsent: () -> Boolean,
    public val hasMeteredUploadConsent: () -> Boolean = { false },
    public val maxSessionUploadBytes: Long = 8L * 1024 * 1024,
    /** Reports cumulative transmitted bytes for the active grant. */
    public val onUploadedBytes: (Long) -> Unit = {},
) {
    init {
        require(maxSessionUploadBytes in 1..32L * 1024 * 1024)
    }
}

/** Aggregate attribution for one verified load. The event excludes URLs, credentials and peer addresses. */
public data class PeerSegmentTransfer(public val bytes: Long, public val relayed: Boolean)
