package com.venturewatch.transport.ble

import com.venturewatch.protocol.Command
import com.venturewatch.protocol.CommandOp
import com.venturewatch.protocol.Entities
import com.venturewatch.protocol.EntityInfo
import com.venturewatch.protocol.Notify
import com.venturewatch.protocol.StateUpdate
import com.venturewatch.transport.SendResult
import com.venturewatch.transport.WatchLinkState
import com.venturewatch.transport.WatchTarget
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
class BleWatchTransportTest {
    private val target = WatchTarget.Ble("F0:F1:F2:F3:F4:F5")

    private fun TestScope.setup(configure: FakePeripheral.() -> Unit = {}): Pair<BleWatchTransport, FakePeripheral> {
        val p =
            FakePeripheral(
                SimulatedWatch(backgroundScope, name = "Venture Watch", clockMs = {
                    testScheduler.currentTime
                })
            )
        p.configure()
        val t = BleWatchTransport(
            backgroundScope,
            { _, onEvent -> FakeGattClient(backgroundScope, p, onEvent).also { p.clients += it } },
            random = Random(1)
        )
        return t to p
    }

    @Test
    fun connectionSequenceFollowsTheSpec() = runTest {
        val (t, p) = setup()
        t.connect(target)
        val s = t.state.value as WatchLinkState.Connected
        assertEquals("Venture Watch", s.info.name)
        assertEquals("0.1.0", s.info.firmware)
        assertEquals(64, s.info.battery)
        assertEquals(247, t.mtu)
        assertEquals(listOf("connect", "mtu 247", "discover", "cccd", "read"), p.log.take(5))
        t.disconnect()
        assertEquals(WatchLinkState.Disconnected, t.state.value)
        assertTrue(p.log.containsAll(listOf("disconnect", "close")))
    }

    @Test
    fun chunkedMessagesBothWaysAtDefaultMtu() = runTest {
        val (t, p) = setup { mtuAnswer = null }
        t.connect(target)
        assertEquals(23, t.mtu)
        val long = "The washing machine has finished its cycle. ".repeat(5)
        assertEquals(SendResult.Ok, t.send(Notify(0, "Laundry", long, 1, "wash", 1)))
        assertEquals(long.take(159) + "…", p.watch.state.value.notifications.single().body)

        t.send(Entities(0, listOf(EntityInfo("light.kitchen", "Kitchen", dim = true))))
        t.send(StateUpdate(0, "light.kitchen", true, 40))
        val got = mutableListOf<Command>()
        backgroundScope.launch {
            t.incoming.collect {
                got += it as Command
                t.respond(it, ok = true)
            }
        }
        p.watch.toggle("light.kitchen")
        runCurrent()
        assertEquals(CommandOp.Toggle, got.single().op)
        assertEquals("Sent", p.watch.state.value.lastCommand)
    }

    @Test
    fun bondsWhenTheWatchRequiresEncryption() = runTest {
        val (t, p) = setup { requiresBonding = true }
        t.connect(target)
        assertTrue(t.state.value is WatchLinkState.Connected)
        assertEquals(listOf("cccd", "bond", "cccd"), p.log.filter { it in setOf("cccd", "bond") })
    }

    @Test
    fun waitsForTheUserToConfirmPairing() = runTest {
        val (t, p) = setup { holdsUntilPaired = true }
        val states = mutableListOf<WatchLinkState>()
        backgroundScope.launch { t.state.collect { states += it } }
        t.connect(target)
        assertTrue(t.state.value.toString(), t.state.value is WatchLinkState.Connected)
        assertTrue("showed the pairing prompt state", WatchLinkState.Pairing in states)
        assertEquals("one connection, no drop while waiting", 1, p.clients.size)
    }

    @Test
    fun otherDevicesAreRefused() = runTest {
        val (t, p) = setup { isWatch = false }
        t.connect(target)
        val s = t.state.value as WatchLinkState.Failed
        assertEquals("This device is not a Venture Watch.", s.reason)
        advanceTimeBy(120_000)
        assertEquals("no retries for the wrong device", 1, p.clients.size)
    }

    @Test
    fun reconnectsAfterLinkLossWithBackoff() = runTest {
        val (t, p) = setup()
        t.connect(target)
        p.dropLink()
        runCurrent()
        val failed = t.state.value as WatchLinkState.Failed
        assertTrue(failed.reason, failed.reason.contains("Trying again"))
        advanceTimeBy(1_001)
        runCurrent()
        t.state.first { it is WatchLinkState.Connected }
        assertEquals(2, p.clients.size)
        // The watch kept its data; the phone can send again.
        assertEquals(SendResult.Ok, t.send(Notify(0, "Back", "again", 0, null, 1)))
    }

    @Test
    fun failedConnectRetriesUntilTheWatchAppears() = runTest {
        val (t, p) = setup { connectStatus = 133 }
        t.connect(target)
        assertTrue((t.state.value as WatchLinkState.Failed).reason.contains("133"))
        p.connectStatus = 0
        advanceTimeBy(60_000)
        runCurrent()
        assertTrue(t.state.value is WatchLinkState.Connected)
    }

    @Test
    fun disconnectStopsReconnecting() = runTest {
        val (t, p) = setup { connectStatus = 133 }
        t.connect(target)
        t.disconnect()
        val attempts = p.clients.size
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(attempts, p.clients.size)
        assertEquals(WatchLinkState.Disconnected, t.state.value)
    }

    @Test
    fun backoffGrowsToSixtySeconds() = runTest {
        val (t, _) = setup()
        val delays = (0..8).map { t.backoffDelayMs(it) }
        delays.forEachIndexed { i, d ->
            val cap = minOf(60_000L, 1_000L shl minOf(i, 6))
            assertTrue("attempt $i: $d", d in cap / 2..cap)
        }
    }

    @Test
    fun infoParsingIsForgiving() {
        assertEquals(
            InfoCharacteristic(1, "0.1.0", 87),
            InfoCharacteristic.parse("""{"v":1,"fw":"0.1.0","bat":87,"x":1}""".toByteArray())
        )
        assertEquals(InfoCharacteristic(1, null, null), InfoCharacteristic.parse("""{"v":1,"bat":-1}""".toByteArray()))
        assertEquals(InfoCharacteristic(null, null, null), InfoCharacteristic.parse("garbage".toByteArray()))
    }
}
