package com.venturewatch.companion.notify

import com.venturewatch.protocol.Notify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NotifyQueueTest {
    private var now = 1_000_000L
    private val queue = NotifyQueue(maxSize = 3, ttlMs = 30 * 60_000L) { now }

    private fun n(title: String, tag: String? = null) = Notify(0, title = title, body = "", tag = tag, ts = 1)

    private fun titles() = queue.snapshot().map { it.title }

    @Test
    fun keepsOrderOldestFirst() {
        queue.add(n("a"))
        queue.add(n("b"))
        queue.add(n("c"))
        assertEquals(listOf("a", "b", "c"), titles())
        assertEquals("a", queue.peek()?.title)
    }

    @Test
    fun sameTagReplacesAndMovesToTheEnd() {
        queue.add(n("door opened", "door"))
        queue.add(n("washer done", "washer"))
        queue.add(n("door closed", "door"))
        assertEquals(listOf("washer done", "door closed"), titles())
    }

    @Test
    fun untaggedNeverReplace() {
        queue.add(n("x"))
        queue.add(n("x"))
        assertEquals(2, queue.size)
    }

    @Test
    fun dropsOldestBeyondMax() {
        listOf("a", "b", "c", "d").forEach { queue.add(n(it)) }
        assertEquals(listOf("b", "c", "d"), titles())
    }

    @Test
    fun expiresAfterTtl() {
        queue.add(n("old"))
        now += 20 * 60_000L
        queue.add(n("new"))
        now += 10 * 60_000L + 1 // "old" is now 30 min + 1 ms old
        assertEquals("new", queue.peek()?.title)
        now += 20 * 60_000L
        assertNull(queue.peek())
    }

    @Test
    fun clearRemovesTag() {
        queue.add(n("door", "door"))
        queue.add(n("other"))
        queue.clear("door")
        assertEquals(listOf("other"), titles())
    }

    @Test
    fun restoreAppliesLimits() {
        val saved = listOf("a", "b", "c", "d").map { QueuedNotify(it, "", 1, null, 1, now) } +
            QueuedNotify("expired", "", 1, null, 1, now - 31 * 60_000L)
        queue.restore(saved)
        assertEquals(listOf("b", "c", "d"), titles()) // expired dropped first, then the max of 3
    }
}

class QueuedNotifyJsonTest {
    @Test
    fun roundTripsThroughJson() {
        // NotifyStore saves the queue as JSON: needs the serialization plugin on :app.
        val items =
            listOf(
                QueuedNotify("Front door", "Opened", 2, "door", 1_765_200_000, 42),
                QueuedNotify("x", "", 0, null, 1, 2)
            )
        val json = kotlinx.serialization.json.Json.encodeToString(items)
        assertEquals(items, kotlinx.serialization.json.Json.decodeFromString<List<QueuedNotify>>(json))
    }
}
