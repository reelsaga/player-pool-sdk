package com.reelsaga.playback.pool

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PlayerPoolTest {
    @Test
    fun retainsPlayersByItemAcrossFeedReorderAndRecyclesOnlyTheOutgoingSlot() {
        val fixture = Fixture(2)
        val session = fixture.pool.openSession()
        val a = item("a")
        val b = item("b")
        val c = item("c")
        session.submit(listOf(a, b, c), 0)
        session.setVisible(true)
        session.play()
        val surface = fixture.bind(session)
        assertTrue(fixture.players.isEmpty())
        fixture.pool.setForeground(true)

        val starting = assertNotNull(surface.player)
        val warmed = assertNotNull(fixture.find("b"))
        assertEquals(2, fixture.players.size)
        session.submit(listOf(c, a, b), 2, PlaybackDirection.BACKWARD)

        assertSame(warmed, surface.player)
        assertSame(starting, fixture.find("a"))
        assertEquals(1, warmed.preparations)
        assertEquals(1, starting.preparations)
        fixture.assertOnlyPlaying(warmed)

        session.select(0, PlaybackDirection.FORWARD)
        assertSame(warmed, fixture.find("c"))
        assertEquals(2, fixture.players.size)
        fixture.assertOnlyPlaying(warmed)
    }

    @Test
    fun enforcesSingleScreenOwnerAndRestoresItsPositionWhenPresentedAgain() {
        val fixture = Fixture(2)
        val first = fixture.screen("first")
        val earlier = assertNotNull(first.surface.player)
        earlier.seekTo(900)
        val second = fixture.screen("second")

        assertNull(first.surface.player)
        assertFalse(first.session.seekTo(300))
        fixture.assertOnlyPlaying(assertNotNull(second.surface.player))

        second.session.close()
        assertNull(second.surface.player)
        assertEquals(900L, first.session.snapshot().positionMs)
        fixture.assertOnlyPlaying(assertNotNull(first.surface.player))
        assertEquals(1, fixture.players.size)
    }

    @Test
    fun neverPlaysWithoutForegroundVisibilityAndAnAttachedSurface() {
        val fixture = Fixture(3)
        val session = fixture.pool.openSession()
        val items = listOf(item("a"), item("b"), item("c"))
        session.submit(items, 0)
        session.play()
        session.setVisible(true)
        fixture.pool.setForeground(true)

        assertFalse(fixture.players.any { it.playing })
        val bound = fixture.bind(session)
        assertTrue(assertNotNull(bound.player).playing)
        bound.player?.seekTo(4_500)
        fixture.pool.setForeground(false)
        assertNull(bound.player)
        assertTrue(fixture.players.all { it.released })
        assertFalse(fixture.players.any { it.playing })

        session.pause()
        fixture.pool.setForeground(true)
        assertEquals(4_500L, session.snapshot().positionMs)
        assertFalse(fixture.players.any { it.playing })
    }

    @Test
    fun replacingTheSameIdWithANewUrlPreparesAFreshSource() {
        val fixture = Fixture(2)
        val screen = fixture.screen("promo")
        val player = assertNotNull(screen.surface.player)
        player.seekTo(7500)
        screen.session.submit(listOf(item("promo", "updated")), 0)
        assertSame(player, screen.surface.player)
        assertEquals(2, player.preparations)
        assertEquals(0L, player.position)
        assertEquals(item("promo", "updated"), player.item)
    }

    @Test
    fun releasesWarmPlayersOnPressureOrWhenPreloadingIsDisabled() {
        val fixture = Fixture(3)
        val session = fixture.pool.openSession()
        session.submit((0..4).map { item(it.toString()) }, 2, PlaybackDirection.BACKWARD)
        fixture.pool.setForeground(true)
        session.setVisible(true)
        val surface = fixture.bind(session)
        val selected = assertNotNull(surface.player)
        assertEquals(setOf("2", "1", "3"), fixture.liveIds())

        fixture.pool.resize(1)
        assertEquals(setOf("2"), fixture.liveIds())
        assertSame(selected, surface.player)
        fixture.pool.setPreloadingEnabled(false)
        fixture.pool.resize(3)
        assertEquals(setOf("2"), fixture.liveIds())
    }

    @Test
    fun closingASupersededSurfaceDoesNotDetachTheCurrentSurface() {
        val fixture = Fixture(1)
        val screen = fixture.screen("active")
        val replacement = fixture.bind(screen.session)
        val current = replacement.player
        assertNotNull(current)
        assertNull(screen.surface.player)

        screen.surface.binding.close()
        assertSame(current, replacement.player)
        replacement.binding.close()
        assertNull(replacement.player)
        assertFalse(fixture.players.any { it.playing })
    }

    @Test
    fun validatesSelectionClipAndControlsAndDisposesThePoolOnce() {
        val fixture = Fixture(1)
        val session = fixture.pool.openSession()
        assertFailsWith<IllegalArgumentException> { fixture.pool.resize(0) }
        assertFailsWith<IllegalArgumentException> { session.select(0) }
        assertFailsWith<IllegalArgumentException> { session.submit(listOf(item("x"), item("x")), 0) }
        assertFailsWith<IllegalArgumentException> { PlaybackClip(5, 5) }
        assertFailsWith<IllegalArgumentException> { session.setSpeed(Float.NaN) }
        assertFalse(session.retry())
        val screen = fixture.screen("video")
        assertTrue(screen.session.seekTo(-100))
        assertEquals(0L, screen.session.snapshot().positionMs)
        assertTrue(screen.session.retry())
        fixture.pool.close()
        fixture.pool.close()
        session.close()
        screen.surface.binding.close()
        assertTrue(fixture.players.all { it.releaseCount == 1 })
        assertFailsWith<IllegalStateException> { screen.session.play() }
    }

    private fun item(id: String, version: String = "first") =
        PlaybackItem(id, "https://media.example/$id-$version.m3u8", PlaybackFormat.HLS)

    private class Fixture(capacity: Int) {
        val players = mutableListOf<FakePlayer>()
        val pool = PlayerPool(capacity, {}) { FakePlayer().also { players += it } }

        fun bind(session: PlaybackSession): FakeSurface = FakeSurface().also {
            it.binding = session.bind(it)
        }

        fun screen(id: String): Screen {
            val session = pool.openSession()
            val surface = bind(session)
            session.submit(listOf(PlaybackItem(id, "https://media.example/$id.m3u8", PlaybackFormat.HLS)), 0)
            session.play()
            session.setVisible(true)
            pool.setForeground(true)
            return Screen(session, surface)
        }

        fun find(id: String): FakePlayer? = players.firstOrNull { it.item?.id == id }
        fun liveIds(): Set<String> = players.mapNotNull { it.item?.id }.toSet()
        fun assertOnlyPlaying(expected: FakePlayer) {
            assertEquals(listOf(expected), players.filter { it.playing })
        }
    }

    private data class Screen(val session: PlaybackSession, val surface: FakeSurface)

    private class FakeSurface : SurfaceTarget {
        lateinit var binding: PlaybackSurfaceBinding
        var player: FakePlayer? = null

        override fun attach(player: NativePlayer) { this.player = player as FakePlayer }
        override fun detach() { player = null }
    }

    private class FakePlayer : NativePlayer {
        var item: PlaybackItem? = null
        var playing = false
        var position = 0L
        var preparations = 0
        var releaseCount = 0
        val released get() = releaseCount > 0

        override fun prepare(item: PlaybackItem, selected: Boolean, resumeMs: Long?) {
            if (this.item == item) return
            this.item = item
            position = resumeMs ?: 0L
            preparations++
        }

        override fun play(speed: Float) { playing = true }
        override fun pause() { playing = false }
        override fun seekTo(positionMs: Long) { position = positionMs }
        override fun retry() = Unit
        override fun snapshot() = PlaybackSnapshot(itemId = item?.id, positionMs = position)

        override fun clear() {
            pause()
            item = null
            position = 0L
        }

        override fun close() {
            clear()
            releaseCount++
        }
    }
}
