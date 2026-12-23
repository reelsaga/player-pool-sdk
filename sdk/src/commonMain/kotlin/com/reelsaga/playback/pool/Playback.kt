package com.reelsaga.playback.pool

public enum class PlaybackFormat { HLS, PROGRESSIVE }

public enum class PlaybackDirection { FORWARD, BACKWARD }

public enum class PlaybackPhase { IDLE, PREPARING, READY, PLAYING, BUFFERING, ENDED, FAILED }

public data class PlaybackClip(public val startMs: Long, public val endMs: Long) {
    init {
        require(startMs >= 0 && endMs > startMs && endMs <= Long.MAX_VALUE / 1_000)
    }
}

/** The host supplies an authorized source and a stable, screen-local item ID. */
public data class PlaybackItem(
    public val id: String,
    public val url: String,
    public val format: PlaybackFormat,
    public val clip: PlaybackClip? = null,
) {
    init {
        require(id.isNotBlank())
        require(url.isNotBlank())
    }

    override fun toString(): String = "PlaybackItem(id=$id, format=$format)"
}

/** Positions are relative to the clip start. Duration is null until known. */
public data class PlaybackSnapshot(
    public val itemId: String? = null,
    public val phase: PlaybackPhase = PlaybackPhase.IDLE,
    public val positionMs: Long = 0,
    public val bufferedMs: Long = 0,
    public val durationMs: Long? = null,
    public val errorCode: String? = null,
)
