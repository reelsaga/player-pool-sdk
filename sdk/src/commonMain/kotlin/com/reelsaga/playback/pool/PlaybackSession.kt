package com.reelsaga.playback.pool

/** Own a session for one scrollable feed or playback screen. */
public class PlaybackSession internal constructor(private val pool: PlayerPool) : AutoCloseable {
    internal var items: List<PlaybackItem> = emptyList()
        private set
    internal var index: Int = -1
        private set
    internal var direction: PlaybackDirection = PlaybackDirection.FORWARD
        private set
    internal var wantsPlayback: Boolean = false
        private set
    internal var speed: Float = 1f
        private set
    internal var resumePoint: ResumePoint? = null
    internal var surface: SurfaceTarget? = null

    internal val selectedItem: PlaybackItem? get() = items.getOrNull(index)

    /** Supply the current ordered feed. Use -1 for a feed with no selection. */
    public fun submit(
        items: List<PlaybackItem>,
        selectedIndex: Int,
        direction: PlaybackDirection = PlaybackDirection.FORWARD,
    ) {
        pool.checkSession(this)
        require(selectedIndex == -1 || selectedIndex in items.indices)
        require(items.distinctBy { it.id }.size == items.size) { "Playback item IDs must be unique" }
        this.items = items.toList()
        this.direction = direction
        index = selectedIndex
        pool.changed(this)
    }

    public fun select(index: Int, direction: PlaybackDirection = PlaybackDirection.FORWARD) {
        pool.checkSession(this)
        require(index in items.indices)
        this.index = index
        this.direction = direction
        pool.changed(this)
    }

    /** A newly visible screen becomes the playback owner. */
    public fun setVisible(visible: Boolean): Unit = pool.setVisible(this, visible)

    public fun play() {
        pool.checkSession(this)
        wantsPlayback = true
        pool.changed(this)
    }

    public fun pause() {
        pool.checkSession(this)
        wantsPlayback = false
        pool.changed(this)
    }

    public fun setSpeed(speed: Float) {
        pool.checkSession(this)
        require(speed.isFinite() && speed in 0.25f..4f)
        this.speed = speed
        pool.changed(this)
    }

    public fun seekTo(positionMs: Long): Boolean = pool.seekTo(this, positionMs)

    public fun retry(): Boolean = pool.retry(this)

    public fun snapshot(): PlaybackSnapshot = pool.snapshot(this)

    public override fun close(): Unit = pool.closeSession(this)

    internal fun selectedPlayer(): NativePlayer? = pool.selectedPlayer(this)

    internal fun bind(target: SurfaceTarget): PlaybackSurfaceBinding {
        pool.checkSession(this)
        surface = target
        pool.changed(this)
        return PlaybackSurfaceBinding {
            if (pool.hasSession(this) && surface === target) {
                surface = null
                pool.changed(this)
            }
        }
    }
}

/** Close when the host view is disposed. A superseded binding can be closed safely. */
public class PlaybackSurfaceBinding internal constructor(unbind: () -> Unit) : AutoCloseable {
    private var unbind: (() -> Unit)? = unbind

    public override fun close() {
        unbind?.invoke()
        unbind = null
    }
}
