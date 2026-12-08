package com.venturewatch.companion.notify

import com.venturewatch.protocol.Notify
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NotifyMappingTest {
    private fun data(vararg pairs: Pair<String, Any>) = JsonObject(
        pairs.associate { (k, v) ->
            k to when (v) {
                is Boolean -> JsonPrimitive(v)
                is Number -> JsonPrimitive(v)
                else -> JsonPrimitive(v.toString())
            }
        }
    )

    @Test
    fun mapsTheScriptsFields() {
        val r = NotifyMapping.fromEvent(
            data("title" to "Front door", "message" to "Front door opened", "priority" to "high", "tag" to "door"),
            "2026-12-08T19:05:30.663492+00:00",
            nowMs = 0
        )
        assertEquals(
            HaNotifyRequest.Show(Notify(0, "Front door", "Front door opened", Notify.PRIO_URGENT, "door", 1796756730)),
            r
        )
    }

    @Test
    fun emptyTagIsNoTagAndDefaultsApply() {
        val r = NotifyMapping.fromEvent(
            data("message" to "Hi", "tag" to ""),
            null,
            nowMs = 5_000
        ) as HaNotifyRequest.Show
        assertEquals(NotifyMapping.DEFAULT_TITLE, r.notify.title)
        assertEquals(null, r.notify.tag)
        assertEquals(Notify.PRIO_NORMAL, r.notify.prio)
        assertEquals(5L, r.notify.ts)
    }

    @Test
    fun priorityWords() {
        assertEquals(Notify.PRIO_SILENT, NotifyMapping.priority("low"))
        assertEquals(Notify.PRIO_NORMAL, NotifyMapping.priority("normal"))
        assertEquals(Notify.PRIO_URGENT, NotifyMapping.priority("HIGH"))
        assertEquals(Notify.PRIO_NORMAL, NotifyMapping.priority("weird"))
    }

    @Test
    fun longTextIsShortenedForTheWatch() {
        val r = NotifyMapping.fromEvent(data("title" to "t".repeat(50), "message" to "b".repeat(300)), null, 0)
            as HaNotifyRequest.Show
        assertEquals(32, r.notify.title.codePointCount(0, r.notify.title.length))
        assertTrue(r.notify.body.endsWith("…"))
        assertEquals(160, r.notify.body.codePointCount(0, r.notify.body.length))
    }

    @Test
    fun clearAndInvalid() {
        assertEquals(
            HaNotifyRequest.Clear("door"),
            NotifyMapping.fromEvent(data("clear" to true, "tag" to "door"), null, 0)
        )
        assertTrue(NotifyMapping.fromEvent(data("clear" to true), null, 0) is HaNotifyRequest.Invalid)
        assertTrue(NotifyMapping.fromEvent(data("priority" to "high"), null, 0) is HaNotifyRequest.Invalid)
    }
}
