package com.reelsaga.playback.pool

import android.app.ActivityManager
import android.content.Context
import android.os.Looper
import android.view.SurfaceView
import android.view.TextureView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import `in`.reelsaga.delivery.DeliverySession
import `in`.reelsaga.delivery.PlaybackContext
import `in`.reelsaga.delivery.media3.DeliveryDataSource

@UnstableApi
public class AndroidPlaybackSources(
    public val mediaItem: (PlaybackItem) -> MediaItem = { MediaItem.fromUri(it.url) },
    public val upstream: ((PlaybackItem) -> DataSource.Factory)? = null,
    public val mediaSource: ((MediaItem, DataSource.Factory) -> MediaSource)? = null,
)

@UnstableApi
public fun createAndroidPlayerPool(
    context: Context,
    maxPlayers: Int = 2,
    sources: AndroidPlaybackSources = AndroidPlaybackSources(),
    configurePlayer: ExoPlayer.Builder.() -> Unit = {},
): PlayerPool {
    checkMainThread()
    checkedCapacity(maxPlayers)
    return createAndroidPlayerPool(context, maxPlayers, sources, configurePlayer, null)
}

/** Enable SDK-owned delivery from a publisher's internet catalog for this pool. */
@UnstableApi
public fun createAndroidPlayerPool(
    context: Context,
    peerDelivery: AndroidPeerDelivery,
    maxPlayers: Int = 2,
    sources: AndroidPlaybackSources = AndroidPlaybackSources(),
    configurePlayer: ExoPlayer.Builder.() -> Unit = {},
): PlayerPool {
    checkMainThread()
    checkedCapacity(maxPlayers)
    val delivery = AndroidInternetDelivery(context.applicationContext, peerDelivery)
    return createAndroidPlayerPool(context, maxPlayers, sources, configurePlayer, null, delivery)
}

@UnstableApi
internal fun createAndroidPlayerPool(
    context: Context,
    maxPlayers: Int,
    sources: AndroidPlaybackSources,
    configurePlayer: ExoPlayer.Builder.() -> Unit = {},
    delivery: AndroidPoolDelivery?,
    internetDelivery: AndroidInternetDelivery? = null,
): PlayerPool {
    checkMainThread()
    val app = context.applicationContext
    val requested = checkedCapacity(maxPlayers)
    val memory = app.getSystemService(ActivityManager::class.java)
    val capacity = if (memory?.isLowRamDevice == true) 1 else requested
    val upstream = DefaultDataSource.Factory(app)
    return PlayerPool(capacity, ::checkMainThread, { (delivery ?: internetDelivery)?.close() }) {
        val nativeBuilder = ExoPlayer.Builder(app).apply(configurePlayer)
        val player = nativeBuilder.setLooper(Looper.getMainLooper()).build()
        Media3Player(player, sources, upstream, delivery, internetDelivery)
    }
}

@UnstableApi
public fun PlaybackSession.attachVideo(view: TextureView): PlaybackSurfaceBinding =
    attachMedia3({ it.setVideoTextureView(view) }, { it.clearVideoTextureView(view) })

@UnstableApi
public fun PlaybackSession.attachVideo(view: SurfaceView): PlaybackSurfaceBinding =
    attachMedia3({ it.setVideoSurfaceView(view) }, { it.clearVideoSurfaceView(view) })

/**
 * Connect a host view such as Media3 PlayerView. The callback receives null when the pool
 * detaches the view. Route playback commands through the session.
 */
@UnstableApi
public fun PlaybackSession.attachVideoPlayer(onPlayerChanged: (ExoPlayer?) -> Unit): PlaybackSurfaceBinding =
    attachMedia3(onPlayerChanged, { onPlayerChanged(null) })

/** Borrow the selected player for native listeners and track selection. The pool owns its lifetime. */
@UnstableApi
public fun PlaybackSession.currentAndroidPlayer(): ExoPlayer? = (selectedPlayer() as? Media3Player)?.exo

@UnstableApi
private fun PlaybackSession.attachMedia3(
    attach: (ExoPlayer) -> Unit,
    detach: (ExoPlayer) -> Unit,
): PlaybackSurfaceBinding = bind(object : SurfaceTarget {
    private var player: ExoPlayer? = null

    override fun attach(player: NativePlayer) {
        val exo = (player as Media3Player).exo
        this.player = exo
        attach(exo)
    }

    override fun detach() {
        player?.let(detach)
        player = null
    }
})

private fun checkMainThread() {
    check(Looper.myLooper() == Looper.getMainLooper()) { "Use the Android main thread for playback" }
}

@UnstableApi
private class Media3Player(
    val exo: ExoPlayer,
    private val sources: AndroidPlaybackSources,
    private val defaultUpstream: DataSource.Factory,
    private val poolDelivery: AndroidPoolDelivery?,
    private val internetDelivery: AndroidInternetDelivery?,
) : NativePlayer {
    private var loaded: PlaybackItem? = null
    private var mediaItem: MediaItem? = null
    private var delivery: DeliverySession? = null
    private var internetMedia: AndroidInternetDelivery.Media? = null

    override fun prepare(item: PlaybackItem, selected: Boolean, resumeMs: Long?) {
        val replacingItem = item != loaded
        val media = if (replacingItem) {
            val supplied = sources.mediaItem(item)
            val mimeType = when (item.format) {
                PlaybackFormat.HLS -> MimeTypes.APPLICATION_M3U8
                PlaybackFormat.PROGRESSIVE -> supplied.localConfiguration?.mimeType ?: MimeTypes.VIDEO_UNKNOWN
            }
            val builder = supplied.buildUpon().setMediaId(item.id).setMimeType(mimeType)
            item.clip?.let { clip ->
                builder.setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(clip.startMs)
                        .setEndPositionMs(clip.endMs)
                        .build(),
                )
            }
            builder.build()
        } else {
            requireNotNull(mediaItem)
        }

        val local = media.localConfiguration
        val eligibleHls = item.format == PlaybackFormat.HLS &&
            local?.uri?.toString() == item.url && local.drmConfiguration == null
        val approvedDelivery = if (eligibleHls) poolDelivery?.sessionFor(item.url) else null
        if (!selected && approvedDelivery != null) {
            if (loaded != null) clear()
            return
        }

        if (replacingItem || delivery !== approvedDelivery) {
            val position = if (replacingItem) resumeMs ?: 0L else exo.currentPosition.coerceAtLeast(0)
            pause()
            val upstream = sources.upstream?.invoke(item) ?: defaultUpstream
            val internet = if (eligibleHls) internetDelivery?.media(item) else null
            val factory = approvedDelivery?.let { DeliveryDataSource.Factory(it, upstream) }
                ?: internet?.source(upstream)
                ?: upstream
            val source = sources.mediaSource?.invoke(media, factory)
                ?: DefaultMediaSourceFactory(factory).createMediaSource(media)
            exo.setMediaSource(source, position)
            exo.prepare()
            loaded = item
            mediaItem = media
            internetMedia = internet
        }
        delivery = approvedDelivery
    }

    override fun play(speed: Float) {
        if (delivery != null) loaded?.let { poolDelivery?.play(it) }
        internetMedia?.play(exo)
        if (exo.playbackParameters.speed != speed) exo.setPlaybackSpeed(speed)
        exo.play()
    }

    override fun pause() {
        internetMedia?.pause()
        delivery?.updatePlayback(PlaybackContext())
        exo.pause()
    }

    override fun seekTo(positionMs: Long) {
        val duration = exo.duration
        exo.seekTo(if (duration >= 0) positionMs.coerceAtMost(duration) else positionMs)
    }

    override fun retry() {
        if (exo.playerError != null) exo.prepare()
    }

    override fun snapshot(): PlaybackSnapshot {
        val error = exo.playerError
        val phase = when {
            error != null -> PlaybackPhase.FAILED
            loaded == null -> PlaybackPhase.IDLE
            exo.playbackState == Player.STATE_ENDED -> PlaybackPhase.ENDED
            exo.isPlaying -> PlaybackPhase.PLAYING
            exo.playbackState == Player.STATE_BUFFERING && exo.currentPosition > 0 -> PlaybackPhase.BUFFERING
            exo.playbackState == Player.STATE_READY -> PlaybackPhase.READY
            else -> PlaybackPhase.PREPARING
        }
        return PlaybackSnapshot(
            itemId = loaded?.id,
            phase = phase,
            positionMs = exo.currentPosition.coerceAtLeast(0),
            bufferedMs = exo.bufferedPosition.coerceAtLeast(0),
            durationMs = exo.duration.takeIf { it != C.TIME_UNSET && it >= 0 },
            errorCode = error?.errorCodeName,
        )
    }

    override fun clear() {
        pause()
        delivery = null
        loaded = null
        mediaItem = null
        internetMedia = null
        exo.stop()
        exo.clearMediaItems()
    }

    override fun close() {
        clear()
        exo.release()
    }
}
