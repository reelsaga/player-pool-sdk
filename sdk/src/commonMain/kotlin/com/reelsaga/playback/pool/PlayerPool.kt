package com.reelsaga.playback.pool

/**
 * Own one pool per app playback scene. Call its methods and its sessions on the platform's
 * main thread. A foreground, visible session owns the single playing slot.
 */
public class PlayerPool internal constructor(
    maxPlayers: Int,
    private val checkThread: () -> Unit,
    private val closeResources: () -> Unit = {},
    private val newPlayer: () -> NativePlayer,
) : AutoCloseable {
    private class Slot(val player: NativePlayer) {
        var item: PlaybackItem? = null
    }

    private val sessions = mutableSetOf<PlaybackSession>()
    private val visible = mutableListOf<PlaybackSession>()
    private val slots = mutableListOf<Slot>()
    private var owner: PlaybackSession? = null
    private var active: Slot? = null
    private var attached: SurfaceTarget? = null
    private var foreground = false
    private var preload = true
    private var closed = false

    public var capacity: Int = checkedCapacity(maxPlayers)
        private set

    public fun openSession(): PlaybackSession {
        checkOpen()
        return PlaybackSession(this).also { sessions += it }
    }

    public fun setForeground(foreground: Boolean) {
        checkOpen()
        this.foreground = foreground
        reconcile()
    }

    public fun setPreloadingEnabled(enabled: Boolean) {
        checkOpen()
        preload = enabled
        reconcile()
    }

    /** Reducing capacity releases extra native players immediately. */
    public fun resize(maxPlayers: Int) {
        checkOpen()
        capacity = checkedCapacity(maxPlayers)
        reconcile()
    }

    public override fun close() {
        checkThread()
        if (closed) return
        closed = true
        visible.clear()
        sessions.forEach { it.surface = null }
        sessions.clear()
        detach()
        active = null
        owner = null
        try {
            releaseAllPlayers()
        } finally {
            closeResources()
        }
    }

    internal fun checkSession(session: PlaybackSession) {
        checkOpen()
        check(session in sessions) { "Playback session is closed" }
    }

    internal fun setVisible(session: PlaybackSession, isVisible: Boolean) {
        checkSession(session)
        if (isVisible) {
            if (session !in visible) visible += session
        } else {
            visible.remove(session)
        }
        reconcile()
    }

    internal fun hasSession(session: PlaybackSession): Boolean {
        checkThread()
        return session in sessions
    }

    internal fun closeSession(session: PlaybackSession) {
        checkThread()
        if (!sessions.remove(session)) return
        visible.remove(session)
        session.surface = null
        reconcile()
    }

    internal fun changed(session: PlaybackSession) {
        checkSession(session)
        reconcile()
    }

    internal fun selectedPlayer(session: PlaybackSession): NativePlayer? {
        checkSession(session)
        return active?.takeIf { owner === session }?.player
    }

    internal fun snapshot(session: PlaybackSession): PlaybackSnapshot {
        return selectedPlayer(session)?.snapshot()
            ?: PlaybackSnapshot(itemId = session.selectedItem?.id)
    }

    internal fun seekTo(session: PlaybackSession, positionMs: Long): Boolean {
        checkSession(session)
        val slot = active?.takeIf { owner === session } ?: return false
        slot.player.seekTo(positionMs.coerceAtLeast(0))
        return true
    }

    internal fun retry(session: PlaybackSession): Boolean {
        checkSession(session)
        val slot = active?.takeIf { owner === session } ?: return false
        slot.player.retry()
        return true
    }

    private fun checkOpen() {
        checkThread()
        check(!closed) { "Player pool is closed" }
    }

    private fun reconcile() {
        val nextOwner = visible.lastOrNull().takeIf { foreground }
        val nextItem = nextOwner?.selectedItem
        if (owner !== nextOwner || active?.item != nextItem) {
            if (owner !== nextOwner) {
                val previous = active
                if (previous != null) {
                    owner?.resumePoint = ResumePoint(requireNotNull(previous.item), previous.player.snapshot().positionMs)
                }
            }
            active?.player?.pause()
            detach()
            active = null
            if (owner !== nextOwner) {
                slots.forEach(::clear)
                owner = nextOwner
            }
        }

        if (nextOwner == null || nextItem == null) {
            releaseAllPlayers()
            return
        }

        val desired = retainedItems(nextOwner.items, nextOwner.index, if (preload) capacity else 1, nextOwner.direction)
        slots.filter { it.item != null && it.item !in desired }.forEach(::clear)
        val selected = slotFor(nextItem)
        active = selected
        val resume = nextOwner.resumePoint?.takeIf { it.item == nextItem }?.positionMs
        selected.player.prepare(nextItem, selected = true, resumeMs = resume)
        nextOwner.resumePoint = null

        if (attached !== nextOwner.surface) {
            detach()
            nextOwner.surface?.let {
                it.attach(selected.player)
                attached = it
            }
        }
        desired.drop(1).forEach { item ->
            slotFor(item).player.prepare(item, selected = false, resumeMs = null)
        }
        if (nextOwner.wantsPlayback && attached != null) {
            selected.player.play(nextOwner.speed)
        } else {
            selected.player.pause()
        }

        slots.filter { it.item == null }.forEach { slot ->
            slots.remove(slot)
            slot.player.close()
        }
    }

    private fun slotFor(item: PlaybackItem): Slot {
        slots.firstOrNull { it.item == item }?.let { return it }
        val slot = slots.firstOrNull { it.item == null } ?: Slot(newPlayer()).also { slots += it }
        slot.item = item
        return slot
    }

    private fun clear(slot: Slot) {
        if (slot.item == null) return
        slot.player.clear()
        slot.item = null
    }

    private fun detach() {
        attached?.detach()
        attached = null
    }

    private fun releaseAllPlayers() {
        slots.forEach { it.player.close() }
        slots.clear()
    }
}

internal data class ResumePoint(val item: PlaybackItem, val positionMs: Long)

internal fun checkedCapacity(capacity: Int): Int =
    capacity.also { require(it in 1..4) { "Player pool capacity must be between 1 and 4" } }

internal fun retainedItems(
    items: List<PlaybackItem>,
    index: Int,
    capacity: Int,
    direction: PlaybackDirection,
): List<PlaybackItem> = buildList {
    add(items[index])
    val sign = if (direction == PlaybackDirection.FORWARD) 1 else -1
    var offset = 1
    while (size < capacity && size < items.size) {
        items.getOrNull(index + offset * sign)?.let(::add)
        if (size < capacity) items.getOrNull(index - offset * sign)?.let(::add)
        offset++
    }
}

internal interface NativePlayer {
    fun prepare(item: PlaybackItem, selected: Boolean, resumeMs: Long?)
    fun play(speed: Float)
    fun pause()
    fun seekTo(positionMs: Long)
    fun retry()
    fun snapshot(): PlaybackSnapshot
    fun clear()
    fun close()
}

internal interface SurfaceTarget {
    fun attach(player: NativePlayer)
    fun detach()
}
