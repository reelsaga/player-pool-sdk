@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.reelsaga.playback.pool

import kotlinx.cinterop.readValue
import kotlinx.cinterop.useContents
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemStatusFailed
import platform.AVFoundation.AVPlayerItemStatusReadyToPlay
import platform.AVFoundation.AVPlayerLayer
import platform.AVFoundation.AVPlayerTimeControlStatusPlaying
import platform.AVFoundation.AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate
import platform.AVFoundation.CMTimeRangeValue
import platform.AVFoundation.automaticallyWaitsToMinimizeStalling
import platform.AVFoundation.currentItem
import platform.AVFoundation.currentTime
import platform.AVFoundation.duration
import platform.AVFoundation.error
import platform.AVFoundation.forwardPlaybackEndTime
import platform.AVFoundation.loadedTimeRanges
import platform.AVFoundation.pause
import platform.AVFoundation.play
import platform.AVFoundation.rate
import platform.AVFoundation.replaceCurrentItemWithPlayerItem
import platform.AVFoundation.seekToTime
import platform.AVFoundation.status
import platform.AVFoundation.timeControlStatus
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMake
import platform.CoreMedia.CMTimeRangeGetEnd
import platform.Foundation.NSThread
import platform.Foundation.NSURL
import platform.Foundation.NSValue
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

/**
 * The host can provide an AVPlayerItem for media that requires an authorized asset or resource
 * loader. Audio session, visibility and foreground state belong to the host.
 */
public fun createIosPlayerPool(maxPlayers: Int = 2): PlayerPool =
    createIosPlayerPool(maxPlayers) { item ->
        NSURL.URLWithString(item.url)?.let { AVPlayerItem(uRL = it) }
    }

public fun createIosPlayerPool(
    maxPlayers: Int,
    makeItem: (PlaybackItem) -> AVPlayerItem?,
): PlayerPool {
    checkMainThread()
    return PlayerPool(maxPlayers, ::checkMainThread) { AvFoundationPlayer(makeItem) }
}

public fun PlaybackSession.attachVideo(layer: AVPlayerLayer): PlaybackSurfaceBinding =
    bind(object : SurfaceTarget {
        private var player: AVPlayer? = null

        override fun attach(player: NativePlayer) {
            val avPlayer = (player as AvFoundationPlayer).avPlayer
            this.player = avPlayer
            layer.player = avPlayer
        }

        override fun detach() {
            if (layer.player == player) layer.player = null
            player = null
        }
    })

private fun checkMainThread() {
    check(NSThread.isMainThread) { "Use the iOS main thread for playback" }
}

private class AvFoundationPlayer(
    private val makeItem: (PlaybackItem) -> AVPlayerItem?,
) : NativePlayer {
    val avPlayer = AVPlayer().apply { automaticallyWaitsToMinimizeStalling = true }
    private var loaded: PlaybackItem? = null
    private var seekGeneration = 0L
    private var pendingSeek = false
    private var requestedSpeed: Float? = null

    override fun prepare(item: PlaybackItem, selected: Boolean, resumeMs: Long?) {
        if (loaded == item) return
        clear()
        loaded = item
        val native = makeItem(item) ?: return
        item.clip?.let { native.forwardPlaybackEndTime = CMTimeMake(it.endMs, 1_000) }
        avPlayer.replaceCurrentItemWithPlayerItem(native)
        if (item.clip != null || (resumeMs ?: 0L) > 0) seekTo(resumeMs ?: 0L)
    }

    override fun play(speed: Float) {
        requestedSpeed = speed
        playWhenSeekCompletes()
    }

    override fun pause() {
        requestedSpeed = null
        avPlayer.pause()
    }

    override fun seekTo(positionMs: Long) {
        val item = loaded ?: return
        if (avPlayer.currentItem == null) return
        val duration = durationMs()
        val start = item.clip?.startMs ?: 0
        val position = positionMs.coerceIn(0, duration ?: (Long.MAX_VALUE / 1_000 - start))
        val generation = ++seekGeneration
        pendingSeek = true
        avPlayer.pause()
        val zero = CMTimeMake(0, 1_000)
        avPlayer.seekToTime(
            time = CMTimeMake(start + position, 1_000),
            toleranceBefore = zero,
            toleranceAfter = zero,
        ) {
            dispatch_async(dispatch_get_main_queue()) {
                if (seekGeneration == generation) {
                    pendingSeek = false
                    playWhenSeekCompletes()
                }
            }
        }
    }

    override fun retry() {
        val item = loaded ?: return
        if (snapshot().phase != PlaybackPhase.FAILED) return
        val speed = requestedSpeed
        val position = snapshot().positionMs
        clear()
        prepare(item, selected = true, resumeMs = position)
        if (speed != null) play(speed)
    }

    override fun snapshot(): PlaybackSnapshot {
        val item = loaded ?: return PlaybackSnapshot()
        val native = avPlayer.currentItem
            ?: return PlaybackSnapshot(item.id, PlaybackPhase.FAILED, errorCode = "NO_PLAYER_ITEM")
        val start = item.clip?.startMs ?: 0
        val duration = durationMs()
        val rawPosition = avPlayer.currentTime().let(::CMTimeGetSeconds).millisecondsOrNull() ?: start
        val position = (rawPosition - start).coerceIn(0, duration ?: Long.MAX_VALUE)
        val rawBuffered = native.loadedTimeRanges.mapNotNull { value ->
            val range = (value as? NSValue)?.CMTimeRangeValue ?: return@mapNotNull null
            val rangeStart = CMTimeGetSeconds(range.useContents { this.start.readValue() }).millisecondsOrNull() ?: return@mapNotNull null
            val rangeEnd = CMTimeGetSeconds(CMTimeRangeGetEnd(range)).millisecondsOrNull() ?: return@mapNotNull null
            rangeEnd.takeIf { rawPosition in rangeStart..rangeEnd }
        }.maxOrNull() ?: rawPosition
        val phase = when {
            native.status == AVPlayerItemStatusFailed -> PlaybackPhase.FAILED
            duration != null && position >= duration -> PlaybackPhase.ENDED
            avPlayer.timeControlStatus == AVPlayerTimeControlStatusPlaying -> PlaybackPhase.PLAYING
            avPlayer.timeControlStatus == AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate -> PlaybackPhase.BUFFERING
            native.status == AVPlayerItemStatusReadyToPlay && !pendingSeek -> PlaybackPhase.READY
            else -> PlaybackPhase.PREPARING
        }
        return PlaybackSnapshot(
            itemId = item.id,
            phase = phase,
            positionMs = position,
            bufferedMs = (rawBuffered - start).coerceIn(0, duration ?: Long.MAX_VALUE),
            durationMs = duration,
            errorCode = native.error?.code?.let { "AVPLAYER_$it" },
        )
    }

    override fun clear() {
        seekGeneration++
        pendingSeek = false
        pause()
        avPlayer.replaceCurrentItemWithPlayerItem(null)
        loaded = null
    }

    override fun close(): Unit = clear()

    private fun playWhenSeekCompletes() {
        val speed = requestedSpeed ?: return
        if (pendingSeek || avPlayer.currentItem == null) return
        if (speed == 1f) avPlayer.play() else avPlayer.rate = speed
    }

    private fun durationMs(): Long? {
        val source = avPlayer.currentItem?.duration?.let(::CMTimeGetSeconds)?.millisecondsOrNull()
        val clip = loaded?.clip ?: return source
        return (minOf(source ?: clip.endMs, clip.endMs) - clip.startMs).coerceAtLeast(0)
    }

    private fun Double.millisecondsOrNull(): Long? =
        if (isFinite() && this >= 0) (this * 1_000.0).toLong() else null
}
