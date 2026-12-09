package com.venturewatch.transport

import com.venturewatch.protocol.Ack
import com.venturewatch.protocol.Command
import com.venturewatch.protocol.CommandOp
import com.venturewatch.protocol.Entities
import com.venturewatch.protocol.EntityInfo
import com.venturewatch.protocol.Notify
import com.venturewatch.protocol.NotifyClear
import com.venturewatch.protocol.StateUpdate
import com.venturewatch.protocol.Time
import com.venturewatch.transport.fake.FakeWatchTransport
import com.venturewatch.transport.fake.LinkFaults
import com.venturewatch.transport.fake.SimulatedWatch
import kotlin.random.Random
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class FakeWatchTransportTest {
    private fun TestScope.transport(faults: LinkFaults = LinkFaults.None, mtu: Int = 247): FakeWatchTransport {
        val watch = SimulatedWatch(backgroundScope, clockMs = { testScheduler.currentTime })
        return FakeWatchTransport(backgroundScope, watch, faults, mtu)
    }

    private val kitchen = EntityInfo("light.kitchen", "Kitchen", dim = true)
    private val porch = EntityInfo("light.porch", "Porch", dim = false)

    @Test
    fun connectRunsHandshake() = runTest {
        val t = transport()
        t.connect(WatchTarget.Virtual)
        val s = t.state.value as WatchLinkState.Connected
        assertEquals("Virtual Watch", s.info.name)
        assertEquals(1, s.info.protocolVersion)
        assertEquals(
            listOf(
                "notify", "lights", "switches", "locks", "vibrate", "weather", "hourly", "cameras", "find", "media",
                "players", "brightness", "settings"
            ),
            s.info.caps
        )
        assertEquals("Venture Phone", t.watch.state.value.phoneName)
        t.disconnect()
        assertEquals(WatchLinkState.Disconnected, t.state.value)
        assertEquals(false, t.watch.state.value.connected)
    }

    @Test
    fun watchKeepsWhatItReceives() = runTest {
        val t = transport(mtu = 23)
        t.connect(WatchTarget.Virtual)
        assertEquals(SendResult.Ok, t.send(Time(0, 1_765_200_000, -360)))
        assertEquals(SendResult.Ok, t.send(Entities(0, listOf(porch, kitchen))))
        assertEquals(SendResult.Ok, t.send(StateUpdate(0, "light.kitchen", on = true, bri = 40)))
        assertEquals(SendResult.Ok, t.send(StateUpdate(0, "light.unknown", on = true)))
        assertEquals(SendResult.Ok, t.send(Notify(0, "Door", "Front door opened", 2, "door", 1)))
        assertEquals(SendResult.Ok, t.send(Notify(0, "Door", "Front door closed", 0, "door", 2)))
        assertEquals(SendResult.Ok, t.send(Notify(0, "Laundry", "Done", 1, null, 3)))

        val w = t.watch.state.value
        assertEquals(listOf(porch, kitchen), w.entities)
        assertEquals(setOf("light.kitchen"), w.states.keys)
        assertEquals(listOf("Done", "Front door closed"), w.notifications.map { it.body })
        assertEquals(2, w.vibrations)
        assertEquals(1_765_200_000L - 360 * 60, w.localEpochSeconds(w.timeReceivedAtMs))

        t.send(NotifyClear(0, "door"))
        assertEquals(listOf("Done"), t.watch.state.value.notifications.map { it.body })
    }

    @Test
    fun watchCommandsReachThePhoneAndAreAcked() = runTest {
        val t = transport()
        t.connect(WatchTarget.Virtual)
        t.send(Entities(0, listOf(kitchen)))
        t.send(StateUpdate(0, "light.kitchen", on = true, bri = 40))
        val got = mutableListOf<Command>()
        backgroundScope.launch {
            t.incoming.collect { msg ->
                got += msg as Command
                t.respond(msg, ok = msg.eid == "light.kitchen", err = Ack.ERR_UNKNOWN_ENTITY)
            }
        }
        t.watch.stepBrightness("light.kitchen", up = true)
        runCurrent()
        assertEquals(Command(got[0].id, "light.kitchen", CommandOp.Set, bri = 50), got[0])
        // No optimistic update: still 40 % and "sending" until a state arrives.
        assertEquals(40, t.watch.state.value.states["light.kitchen"]?.bri)
        assertEquals("light.kitchen", t.watch.state.value.sending)
        t.send(StateUpdate(0, "light.kitchen", on = true, bri = 50))
        assertEquals(null, t.watch.state.value.sending)

        t.watch.toggle("light.gone")
        runCurrent()
        assertEquals("Not sent: unknown_entity", t.watch.state.value.lastCommand)
    }

    @Test
    fun unlockingNeedsASecondPressButLockingDoesNot() = runTest {
        val t = transport()
        t.connect(WatchTarget.Virtual)
        val front = EntityInfo("lock.front", "Front Door", EntityInfo.KIND_LOCK, dim = false)
        val coffee = EntityInfo("switch.coffee", "Coffee", EntityInfo.KIND_SWITCH, dim = false)
        t.send(Entities(0, listOf(front, coffee)))
        assertEquals(listOf(front, coffee), t.watch.state.value.entities)
        t.send(StateUpdate(0, "lock.front", on = true, st = StateUpdate.LOCK_LOCKED))
        val got = mutableListOf<Command>()
        backgroundScope.launch {
            t.incoming.collect {
                got += it as Command
                t.respond(it, true)
            }
        }
        t.watch.toggle("lock.front")
        runCurrent()
        assertEquals(emptyList<Command>(), got)
        assertEquals(SimulatedWatch.PRESS_AGAIN, t.watch.state.value.lastCommand)
        assertEquals("lock.front", t.watch.state.value.confirmUnlock)

        advanceTimeBy(SimulatedWatch.CONFIRM_MS + 1) // too late: asks again
        t.watch.toggle("lock.front")
        runCurrent()
        assertEquals(emptyList<Command>(), got)

        t.watch.toggle("lock.front") // in time: sent
        runCurrent()
        assertEquals(listOf("lock.front"), got.map { it.eid })
        assertEquals(null, t.watch.state.value.confirmUnlock)

        t.send(StateUpdate(0, "lock.front", on = false, st = StateUpdate.LOCK_UNLOCKED))
        t.watch.toggle("lock.front") // unlocked: one press locks
        t.watch.toggle("switch.coffee") // switches: one press
        runCurrent()
        assertEquals(listOf("lock.front", "lock.front", "switch.coffee"), got.map { it.eid })
    }

    @Test
    fun dimmingDownFromTenTurnsOff() = runTest {
        val t = transport()
        t.connect(WatchTarget.Virtual)
        t.send(Entities(0, listOf(kitchen)))
        t.send(StateUpdate(0, "light.kitchen", on = true, bri = 10))
        val got = mutableListOf<Command>()
        backgroundScope.launch {
            t.incoming.collect {
                got += it as Command
                t.respond(it, true)
            }
        }
        t.watch.stepBrightness("light.kitchen", up = false)
        runCurrent()
        assertEquals(Command(got[0].id, "light.kitchen", CommandOp.Set, on = false), got[0])
    }

    @Test
    fun sendWhileDisconnectedFailsFast() = runTest {
        val t = transport()
        assertEquals(SendResult.NotConnected, t.send(Notify(0, "a", "b", ts = 0)))
        t.watch.toggle("light.kitchen")
        assertEquals("Not sent: not connected", t.watch.state.value.lastCommand)
    }

    @Test
    fun watchStateSurvivesReconnect() = runTest {
        val t = transport()
        t.connect(WatchTarget.Virtual)
        t.send(Notify(0, "Door", "Opened", 1, "door", 1))
        t.simulateLinkLoss()
        runCurrent()
        assertEquals(WatchLinkState.Disconnected, t.state.value)
        t.connect(WatchTarget.Virtual)
        assertTrue(t.state.value is WatchLinkState.Connected)
        assertEquals(1, t.watch.state.value.notifications.size)
    }

    @Test
    fun lossyLinkStillDeliversEverythingOnce() = runTest {
        // 15 % of frames lost both ways, 20 ms per frame, default MTU: retries must cover it.
        val t = transport(LinkFaults.randomDrops(0.15, frameDelayMs = 20, random = Random(42)), mtu = 23)
        t.connect(WatchTarget.Virtual)
        assertTrue(t.state.value is WatchLinkState.Connected)
        val results = (1..10).map { t.send(Notify(0, "N$it", "Body $it", 0, null, it.toLong())) }
        val delivered = t.watch.received.filterIsInstance<Notify>()
        // A message can fail after 4 attempts; anything delivered must be delivered once.
        assertEquals(delivered.map { it.title }.distinct(), delivered.map { it.title })
        assertEquals(results.count { it == SendResult.Ok }, delivered.size)
        assertTrue(results.count { it == SendResult.Ok } >= 9)
    }

    @Test
    fun handshakeFailsCleanlyWhenWatchIsSilent() = runTest {
        val t = transport(LinkFaults { _, _ -> true })
        t.connect(WatchTarget.Virtual)
        assertTrue(t.state.value is WatchLinkState.Failed)
        assertEquals(SendResult.NotConnected, t.send(Notify(0, "a", "b", ts = 0)))
        t.state.first { it is WatchLinkState.Failed }
    }
}
