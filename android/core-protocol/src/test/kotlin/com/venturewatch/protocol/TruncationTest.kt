package com.venturewatch.protocol

import org.junit.Assert.assertEquals
import org.junit.Test

class TruncationTest {
    private fun cps(s: String) = s.codePointCount(0, s.length)

    @Test
    fun shortTextIsUntouched() {
        assertEquals("Door", Limits.truncate("Door", 32))
        val exact = "x".repeat(32)
        assertEquals(exact, Limits.truncate(exact, 32))
    }

    @Test
    fun longTextEndsInEllipsisWithinTheLimit() {
        val t = Limits.truncate("y".repeat(40), 32)
        assertEquals(32, cps(t))
        assertEquals("y".repeat(31) + "…", t)
    }

    @Test
    fun neverSplitsSurrogatePairs() {
        val emoji = "💡" // 💡, two UTF-16 units, one code point
        val t = Limits.truncate(emoji.repeat(20), 16)
        assertEquals(16, cps(t))
        assertEquals(emoji.repeat(15) + "…", t)
    }

    @Test
    fun encoderEnforcesEveryLimit() {
        val notify = Notify(1, title = "T".repeat(50), body = "B".repeat(500), prio = 9, ts = 0)
        val n = (MessageCodec.decode(MessageCodec.encode(notify)) as DecodeResult.Ok).message as Notify
        assertEquals(Limits.TITLE_MAX, cps(n.title))
        assertEquals(Limits.BODY_MAX, cps(n.body))
        assertEquals('…', n.body.last())
        assertEquals(Notify.PRIO_URGENT, n.prio)

        val many = Entities(2, List(12) { EntityInfo("light.l$it", "A very long light name $it", dim = true) })
        val e = (MessageCodec.decode(MessageCodec.encode(many)) as DecodeResult.Ok).message as Entities
        assertEquals(Limits.MAX_ENTITIES, e.items.size)
        assertEquals("light.l0", e.items.first().eid)
        e.items.forEach { assertEquals(Limits.NAME_MAX, cps(it.name)) }

        val s = (
            MessageCodec.decode(
                MessageCodec.encode(StateUpdate(3, "light.a", true, bri = 150))
            ) as DecodeResult.Ok
            ).message
        assertEquals(100, (s as StateUpdate).bri)
    }
}
