package com.venturewatch.companion.media

import com.venturewatch.protocol.Media
import com.venturewatch.protocol.MediaOp
import com.venturewatch.protocol.Queue
import com.venturewatch.protocol.QueueEntry
import kotlin.math.abs
import kotlinx.coroutines.flow.StateFlow

/** What is playing on the phone, for the watch's Music app (docs/protocol.md "media"). */
interface PhoneMedia {
    /** Changes whenever [now] says something new; its first value starts the watch's copy. */
    val changes: StateFlow<Int>

    /** Whether the app may read media sessions (Android notification access). */
    val access: StateFlow<Boolean>

    /** The `media` message for this moment (id 0). */
    fun now(): Media

    /** Runs a button from the watch ([qid]: the queue entry of [MediaOp.PlayItem]); false when it could not be done. */
    suspend fun command(op: MediaOp, qid: Long? = null): Boolean

    /** The part of the player's queue the watch shows (id 0). */
    suspend fun queue(): Queue

    /** The album art as an encoded picture (any format Android decodes), or null. */
    suspend fun artwork(): ByteArray?
}

/** One media session as read at [readAtMs] (elapsed real time, ms). */
data class PlayerSnapshot(
    val app: String?,
    val title: String?,
    val artist: String?,
    val album: String?,
    val playing: Boolean,
    /** Position at [positionAtMs], or null when the player does not say. */
    val positionMs: Long?,
    val positionAtMs: Long,
    val speed: Float = 1f,
    val durationMs: Long?,
    val artKey: String?
)

data class VolumeSnapshot(val percent: Int, val muted: Boolean)

object NowPlaying {
    /** How far the position may drift from where the watch thinks it is before it is resent. */
    const val POSITION_SLACK_MS = 2_000L

    fun message(access: Boolean, player: PlayerSnapshot?, volume: VolumeSnapshot, nowMs: Long): Media {
        val active = player != null && (player.title != null || player.playing)
        if (!active) return Media(0, active = false, access = access, vol = volume.percent, muted = volume.muted)
        return Media(
            0,
            active = true,
            access = access,
            app = player.app,
            title = player.title,
            artist = player.artist,
            album = player.album,
            playing = player.playing,
            pos = positionAt(player, nowMs),
            dur = player.durationMs,
            vol = volume.percent,
            muted = volume.muted,
            art = player.artKey
        )
    }

    /** The position at [nowMs]: it moves on at the player's speed while playing, never past the end. */
    fun positionAt(p: PlayerSnapshot, nowMs: Long): Long? {
        val base = p.positionMs ?: return null
        val moved = if (p.playing) ((nowMs - p.positionAtMs).coerceAtLeast(0) * p.speed).toLong() else 0L
        val pos = (base + moved).coerceAtLeast(0)
        return p.durationMs?.let { pos.coerceAtMost(it) } ?: pos
    }

    /**
     * Whether [next] (read at [nowMs]) tells the watch something [prev] (sent at [prevAtMs]) did
     * not: any field but the position, or a position away from where the watch has moved it to.
     */
    fun differs(prev: Media?, prevAtMs: Long, next: Media, nowMs: Long): Boolean {
        if (prev == null) return true
        if (prev.copy(pos = null) != next.copy(pos = null)) return true
        val was = prev.pos ?: return next.pos != null
        val now = next.pos ?: return true
        val expected = if (prev.playing) was + (nowMs - prevAtMs) else was
        return abs(now - expected) > POSITION_SLACK_MS
    }

    /** Songs before the current one that the watch's queue still shows. */
    const val QUEUE_BEFORE = 2

    /**
     * The part of [items] the watch shows: [QUEUE_BEFORE] songs before [activeId], then it and
     * what follows, [Queue.MAX_ITEMS] in all; from the start when [activeId] is not in it.
     */
    fun queueWindow(items: List<QueueEntry>, activeId: Long?): Queue {
        val at = items.indexOfFirst { it.qid == activeId }
        val start = if (at < 0) 0 else (at - QUEUE_BEFORE).coerceIn(0, maxOf(0, items.size - Queue.MAX_ITEMS))
        return Queue(0, items.drop(start).take(Queue.MAX_ITEMS), cur = activeId.takeIf { at >= 0 })
    }

    /** Volume as a percentage of the stream's steps. */
    fun percent(current: Int, max: Int): Int = if (max <= 0) 0 else ((current * 100 + max / 2) / max).coerceIn(0, 100)
}
