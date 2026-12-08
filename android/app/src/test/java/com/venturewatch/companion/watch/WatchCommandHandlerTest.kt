package com.venturewatch.companion.watch

import com.venturewatch.ha.HaCommandException
import com.venturewatch.ha.HaNotConnectedException
import com.venturewatch.protocol.Ack
import com.venturewatch.protocol.Command
import com.venturewatch.protocol.CommandOp
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WatchCommandHandlerTest {
    private class FakeLights : LightControl {
        val calls = mutableListOf<String>()
        var fail: (suspend () -> Unit)? = null
        private suspend fun record(call: String) {
            fail?.invoke()
            calls += call
        }
        override suspend fun toggle(entityId: String) = record("toggle $entityId")
        override suspend fun turnOn(entityId: String) = record("on $entityId")
        override suspend fun turnOff(entityId: String) = record("off $entityId")
        override suspend fun setBrightnessPercent(entityId: String, percent: Int) = record("bri $entityId $percent")
    }

    private val lights = FakeLights()
    private val acks = mutableListOf<String>()
    private var online = true

    private fun TestScope.handler() = WatchCommandHandler(
        backgroundScope,
        lights,
        isFavorite = { it.startsWith("light.fav") },
        haConnected = { online },
        respond = { cmd, ok, err -> acks += "${cmd.id}:${if (ok) "ok" else err}" }
    )

    private fun toggle(id: Int, eid: String = "light.fav1") = Command(id, eid, CommandOp.Toggle)
    private fun set(id: Int, bri: Int? = null, on: Boolean? = null, eid: String = "light.fav1") =
        Command(id, eid, CommandOp.Set, on = on, bri = bri)

    @Test
    fun toggleCallsHaAndAcksOk() = runTest {
        handler().handle(toggle(1))
        runCurrent()
        assertEquals(listOf("toggle light.fav1"), lights.calls)
        assertEquals(listOf("1:ok"), acks)
    }

    @Test
    fun setMapsToTheRightService() = runTest {
        val h = handler()
        h.handle(set(1, on = false, eid = "light.fav1"))
        h.handle(set(2, bri = 40, eid = "light.fav2"))
        h.handle(set(3, on = true, eid = "light.fav3"))
        h.handle(set(4, on = false, bri = 70, eid = "light.fav4")) // off wins
        advanceTimeBy(WatchCommandHandler.DEBOUNCE_MS + 1)
        assertEquals(
            setOf("off light.fav1", "bri light.fav2 40", "on light.fav3", "off light.fav4"),
            lights.calls.toSet()
        )
        assertEquals(setOf("1:ok", "2:ok", "3:ok", "4:ok"), acks.toSet())
    }

    @Test
    fun rejectsBeforeCallingHa() = runTest {
        val h = handler()
        h.handle(toggle(1, eid = "light.other"))
        h.handle(set(2))
        h.handle(set(3, bri = 101))
        online = false
        h.handle(toggle(4))
        runCurrent()
        assertEquals(emptyList<String>(), lights.calls)
        assertEquals(
            listOf(
                "1:${Ack.ERR_UNKNOWN_ENTITY}",
                "2:${Ack.ERR_BAD_FIELD}",
                "3:${Ack.ERR_BAD_FIELD}",
                "4:${Ack.ERR_HA_OFFLINE}"
            ),
            acks
        )
    }

    @Test
    fun rapidSetsAreCoalescedToTheLatest() = runTest {
        val h = handler()
        h.handle(set(1, bri = 10))
        advanceTimeBy(100)
        h.handle(set(2, bri = 20))
        advanceTimeBy(100)
        h.handle(set(3, bri = 30))
        h.handle(set(4, bri = 55, eid = "light.fav2")) // other light: own window
        assertEquals(emptyList<String>(), lights.calls)
        advanceTimeBy(51) // 251 ms after the first
        assertEquals(listOf("bri light.fav1 30"), lights.calls)
        assertEquals(listOf("1:ok", "2:ok", "3:ok"), acks)
        advanceTimeBy(WatchCommandHandler.DEBOUNCE_MS)
        assertEquals(listOf("bri light.fav1 30", "bri light.fav2 55"), lights.calls)
    }

    @Test
    fun aSteadyStreamStillReachesHaEveryWindow() = runTest {
        val h = handler()
        for (i in 1..6) {
            h.handle(set(i, bri = i * 10))
            advanceTimeBy(100)
        }
        advanceTimeBy(WatchCommandHandler.DEBOUNCE_MS)
        // windows: [0,250) → 30, [300,550) → 60
        assertEquals(listOf("bri light.fav1 30", "bri light.fav1 60"), lights.calls)
        assertEquals(6, acks.size)
    }

    @Test
    fun setAfterTheWindowStartsANewOne() = runTest {
        val h = handler()
        h.handle(set(1, bri = 10))
        advanceTimeBy(WatchCommandHandler.DEBOUNCE_MS + 1)
        h.handle(set(2, bri = 20))
        advanceTimeBy(WatchCommandHandler.DEBOUNCE_MS + 1)
        assertEquals(listOf("bri light.fav1 10", "bri light.fav1 20"), lights.calls)
    }

    @Test
    fun haErrorsBecomeAckErrors() = runTest {
        val h = handler()
        lights.fail = { throw HaCommandException("not_found", "no such entity") }
        h.handle(toggle(1))
        runCurrent()
        lights.fail = { throw HaNotConnectedException() }
        h.handle(toggle(2))
        runCurrent()
        lights.fail = { withTimeout(10) { delay(1_000) } }
        h.handle(toggle(3))
        advanceTimeBy(20)
        assertEquals(listOf("1:${Ack.ERR_FAILED}", "2:${Ack.ERR_HA_OFFLINE}", "3:${Ack.ERR_FAILED}"), acks)
    }
}
