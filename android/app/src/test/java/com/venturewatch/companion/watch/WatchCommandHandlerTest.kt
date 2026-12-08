package com.venturewatch.companion.watch

import com.venturewatch.ha.EntityState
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
        override suspend fun lock(entityId: String) = record("lock $entityId")
        override suspend fun unlock(entityId: String) = record("unlock $entityId")
        override suspend fun setColor(entityId: String, color: String) = record("color $entityId $color")
    }

    private val lights = FakeLights()
    private val acks = mutableListOf<String>()
    private var online = true
    private var allowUnlock = true
    private val haStates = mutableMapOf<String, String>()
    private val colorModes = mutableMapOf<String, List<String>>()

    private fun entity(id: String, state: String) = EntityState(id, state, null, null, colorModes[id].orEmpty())

    private fun TestScope.handler() = WatchCommandHandler(
        backgroundScope,
        lights,
        isFavorite = { it.startsWith("light.fav") || it.startsWith("lock.fav") || it.startsWith("switch.fav") },
        haConnected = { online },
        respond = { cmd, ok, err -> acks += "${cmd.id}:${if (ok) "ok" else err}" },
        stateOf = { id -> haStates[id]?.let { entity(id, it) } },
        allowUnlock = { allowUnlock }
    )

    @Test
    fun colorsNeedALightThatHasThem() = runTest {
        val h = handler()
        haStates +=
            mapOf("light.fav_rgb" to "on", "light.fav_ct" to "off", "light.fav_plain" to "on", "switch.fav_fan" to "on")
        colorModes +=
            mapOf(
                "light.fav_rgb" to listOf("hs"),
                "light.fav_ct" to listOf("color_temp"),
                "light.fav_plain" to listOf("brightness")
            )
        h.handle(Command(1, "light.fav_rgb", CommandOp.Set, color = Command.COLOR_RED))
        h.handle(Command(2, "light.fav_ct", CommandOp.Set, color = Command.COLOR_WARM))
        h.handle(Command(3, "light.fav_ct", CommandOp.Set, color = Command.COLOR_BLUE)) // no RGB
        h.handle(Command(4, "light.fav_plain", CommandOp.Set, color = Command.COLOR_COOL))
        h.handle(Command(5, "switch.fav_fan", CommandOp.Set, color = Command.COLOR_WARM))
        h.handle(Command(6, "light.fav_rgb", CommandOp.Set, color = "purple"))
        runCurrent()
        assertEquals(setOf("color light.fav_rgb red", "color light.fav_ct warm"), lights.calls.toSet())
        assertEquals(
            setOf(
                "1:ok",
                "2:ok",
                "3:${Ack.ERR_BAD_FIELD}",
                "4:${Ack.ERR_BAD_FIELD}",
                "5:${Ack.ERR_BAD_FIELD}",
                "6:${Ack.ERR_BAD_FIELD}"
            ),
            acks.toSet()
        )
    }

    @Test
    fun lockToggleOnlyEverLocks() = runTest {
        val h = handler()
        haStates += mapOf(
            "lock.fav_front" to "locked",
            "lock.fav_back" to "unlocked",
            "lock.fav_garage" to "jammed",
            "lock.fav_side" to "unlocking",
            "lock.fav_shed" to "unavailable"
        )
        h.handle(toggle(1, "lock.fav_front"))
        h.handle(toggle(2, "lock.fav_back"))
        h.handle(toggle(3, "lock.fav_garage"))
        h.handle(toggle(4, "lock.fav_side"))
        h.handle(toggle(5, "lock.fav_shed"))
        runCurrent()
        assertEquals(
            setOf("lock lock.fav_back", "lock lock.fav_garage"),
            lights.calls.toSet()
        )
        // A locked lock is never unlocked by toggle: the watch must send set on:false.
        assertEquals(
            setOf("1:${Ack.ERR_BAD_FIELD}", "2:ok", "3:ok", "4:${Ack.ERR_BUSY}", "5:${Ack.ERR_FAILED}"),
            acks.toSet()
        )
    }

    @Test
    fun lockSetAndUnlockPermission() = runTest {
        val h = handler()
        haStates["lock.fav_front"] = "locked"
        allowUnlock = false
        h.handle(toggle(1, "lock.fav_front"))
        h.handle(set(2, on = false, eid = "lock.fav_front"))
        h.handle(set(3, on = true, eid = "lock.fav_front")) // locking is always allowed
        h.handle(set(4, bri = 50, eid = "lock.fav_front"))
        h.handle(toggle(5, "lock.not_a_favorite"))
        runCurrent()
        assertEquals(listOf("lock lock.fav_front"), lights.calls)
        assertEquals(
            setOf(
                "1:${Ack.ERR_BAD_FIELD}",
                "2:${Ack.ERR_NOT_ALLOWED}",
                "3:ok",
                "4:${Ack.ERR_BAD_FIELD}",
                "5:${Ack.ERR_UNKNOWN_ENTITY}"
            ),
            acks.toSet()
        )
    }

    @Test
    fun switchesToggleAndRefuseBrightness() = runTest {
        val h = handler()
        h.handle(toggle(1, "switch.fav_coffee"))
        h.handle(set(2, on = false, eid = "switch.fav_coffee"))
        h.handle(set(3, bri = 40, eid = "switch.fav_coffee"))
        advanceTimeBy(WatchCommandHandler.DEBOUNCE_MS + 1)
        assertEquals(listOf("toggle switch.fav_coffee", "off switch.fav_coffee"), lights.calls)
        assertEquals(setOf("1:ok", "2:ok", "3:${Ack.ERR_BAD_FIELD}"), acks.toSet())
    }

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
