package com.venturewatch.companion.media

import com.venturewatch.protocol.Media
import com.venturewatch.protocol.QueueEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NowPlayingTest {
    private val song = PlayerSnapshot(
        app = "Music",
        title = "A song",
        artist = "Someone",
        album = "An album",
        playing = true,
        positionMs = 10_000,
        positionAtMs = 1_000,
        durationMs = 200_000,
        artKey = "k1"
    )
    private val vol = VolumeSnapshot(40, muted = false)

    @Test
    fun positionMovesOnWhilePlaying() {
        assertEquals(15_000L, NowPlaying.positionAt(song, 6_000))
        assertEquals(10_000L, NowPlaying.positionAt(song.copy(playing = false), 6_000))
        assertEquals(20_000L, NowPlaying.positionAt(song.copy(speed = 2f), 6_000))
        assertEquals(200_000L, NowPlaying.positionAt(song, 1_000_000))
        assertNull(NowPlaying.positionAt(song.copy(positionMs = null), 6_000))
    }

    @Test
    fun messageOfAPlayer() {
        val m = NowPlaying.message(true, song, vol, 3_000)
        assertEquals(
            Media(
                0, active = true, app = "Music", title = "A song", artist = "Someone", album = "An album",
                playing = true, pos = 12_000, dur = 200_000, vol = 40, art = "k1"
            ),
            m
        )
        // No session, or one with nothing loaded: nothing playing, but the volume still counts.
        assertEquals(Media(0, active = false, vol = 40), NowPlaying.message(true, null, vol, 0))
        assertEquals(
            Media(0, active = false, access = false, vol = 0, muted = true),
            NowPlaying.message(false, null, VolumeSnapshot(0, true), 0)
        )
        assertFalse(NowPlaying.message(true, song.copy(title = null, playing = false), vol, 0).active)
    }

    @Test
    fun onlyRealChangesAreResent() {
        val first = NowPlaying.message(true, song, vol, 1_000)
        assertTrue(NowPlaying.differs(null, 0, first, 1_000))
        // 30 s later, still playing on time: the watch has moved it on itself.
        assertFalse(NowPlaying.differs(first, 1_000, NowPlaying.message(true, song, vol, 31_000), 31_000))
        // Seeked back.
        val seeked = song.copy(positionMs = 0, positionAtMs = 30_000)
        assertTrue(NowPlaying.differs(first, 1_000, NowPlaying.message(true, seeked, vol, 31_000), 31_000))
        // Paused, volume, track.
        assertTrue(
            NowPlaying.differs(first, 1_000, NowPlaying.message(true, song.copy(playing = false), vol, 2_000), 2_000)
        )
        assertTrue(
            NowPlaying.differs(first, 1_000, NowPlaying.message(true, song, VolumeSnapshot(47, false), 2_000), 2_000)
        )
        assertTrue(
            NowPlaying.differs(first, 1_000, NowPlaying.message(true, song.copy(title = "B"), vol, 2_000), 2_000)
        )
    }

    @Test
    fun queueAroundTheCurrentSong() {
        val songs = List(50) { QueueEntry(100L + it, "Song $it") }
        // Two before the current one, then 18 more.
        val mid = NowPlaying.queueWindow(songs, 110)
        assertEquals(108L, mid.items.first().qid)
        assertEquals(20, mid.items.size)
        assertEquals(110L, mid.cur)
        // At the start, and near the end (the window stays full).
        assertEquals(100L, NowPlaying.queueWindow(songs, 100).items.first().qid)
        assertEquals(130L, NowPlaying.queueWindow(songs, 148).items.first().qid)
        // Not in the queue: from the start, no current one. Short queues are sent whole.
        val unknown = NowPlaying.queueWindow(songs, 7)
        assertEquals(100L, unknown.items.first().qid)
        assertNull(unknown.cur)
        assertEquals(3, NowPlaying.queueWindow(songs.take(3), 102).items.size)
        assertEquals(0, NowPlaying.queueWindow(emptyList(), null).items.size)
    }

    @Test
    fun volumePercent() {
        assertEquals(0, NowPlaying.percent(0, 15))
        assertEquals(47, NowPlaying.percent(7, 15))
        assertEquals(100, NowPlaying.percent(15, 15))
        assertEquals(0, NowPlaying.percent(3, 0))
    }
}
