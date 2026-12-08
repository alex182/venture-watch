package com.venturewatch.companion.notify

import com.venturewatch.protocol.Notify
import kotlinx.serialization.Serializable

/** A notification waiting for the watch, as stored in DataStore. */
@Serializable
data class QueuedNotify(
    val title: String,
    val body: String,
    val prio: Int,
    val tag: String? = null,
    val ts: Long,
    /** Phone time when it was queued; the TTL counts from here. */
    val queuedAtMs: Long
) {
    fun toMessage() = Notify(0, title = title, body = body, prio = prio, tag = tag, ts = ts)

    companion object {
        fun of(n: Notify, nowMs: Long) = QueuedNotify(n.title, n.body, n.prio, n.tag, n.ts, nowMs)
    }
}

/**
 * Notifications waiting for the watch, oldest first (T12, docs/protocol.md §6).
 * - A new one with the same tag as a queued one replaces it (and moves to the end).
 * - At most [maxSize]; the oldest are dropped first.
 * - Ones queued more than [ttlMs] ago are dropped.
 * Not thread-safe: [NotificationForwarder] guards it with a mutex.
 */
class NotifyQueue(var maxSize: Int = DEFAULT_MAX, var ttlMs: Long = DEFAULT_TTL_MS, private val clockMs: () -> Long) {
    private val items = ArrayList<QueuedNotify>()

    val size get() = items.size

    fun add(n: Notify) {
        if (n.tag != null) items.removeAll { it.tag == n.tag }
        items += QueuedNotify.of(n, clockMs())
        while (items.size > maxSize) items.removeAt(0)
    }

    /** Removes queued notifications with [tag] (notify_clear). */
    fun clear(tag: String) {
        items.removeAll { it.tag == tag }
    }

    /** Drops expired ones; returns how many. */
    fun expire(): Int {
        val now = clockMs()
        val before = items.size
        items.removeAll { now - it.queuedAtMs > ttlMs }
        return before - items.size
    }

    /** The oldest unexpired notification, without removing it. */
    fun peek(): QueuedNotify? {
        expire()
        return items.firstOrNull()
    }

    fun remove(item: QueuedNotify) {
        items.remove(item)
    }

    fun snapshot(): List<QueuedNotify> = items.toList()

    fun restore(saved: List<QueuedNotify>) {
        items.clear()
        items += saved
        expire() // first, so expired entries don't push out valid ones
        while (items.size > maxSize) items.removeAt(0)
    }

    companion object {
        const val DEFAULT_MAX = 20
        const val DEFAULT_TTL_MS = 30 * 60 * 1000L
    }
}
