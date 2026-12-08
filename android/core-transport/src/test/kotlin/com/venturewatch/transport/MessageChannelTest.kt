package com.venturewatch.transport

import app.cash.turbine.test
import com.venturewatch.protocol.Ack
import com.venturewatch.protocol.Command
import com.venturewatch.protocol.CommandOp
import com.venturewatch.protocol.FrameEncoder
import com.venturewatch.protocol.Notify
import com.venturewatch.protocol.StateUpdate
import com.venturewatch.transport.fake.Direction
import com.venturewatch.transport.fake.FramePipe
import com.venturewatch.transport.fake.LinkFaults
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class MessageChannelTest {
    private class Ends(scope: CoroutineScope, faults: LinkFaults, mtu: Int = 23) {
        val events = mutableListOf<LinkEvent>()
        val pipe = FramePipe(scope, faults, mtu)
        val phone = MessageChannel(pipe.phone, scope, onEvent = { events += it })
        val watch = MessageChannel(pipe.watch, scope)

        fun close() {
            phone.close()
            watch.close()
            pipe.close()
        }
    }

    /** The watch acks everything it gets with ok:true and records it. */
    private fun TestScope.autoAckWatch(ends: Ends, got: MutableList<Any>) = backgroundScope.launch {
        ends.watch.incoming.collect {
            got += it
            ends.watch.respond(it, ok = true)
        }
    }

    private val notify = Notify(0, "Front door", "Front door opened", 1, "door", 1_765_200_000)

    @Test
    fun deliversChunkedMessageAndGetsAck() = runTest {
        val ends = Ends(backgroundScope, LinkFaults.None)
        val got = mutableListOf<Any>()
        autoAckWatch(ends, got)
        assertEquals(SendResult.Ok, ends.phone.send(notify))
        assertEquals(listOf(notify.copy(id = 0)), got)
        ends.close()
    }

    @Test
    fun retriesAfterDroppedFrameWithTheSameId() = runTest {
        var dropped = 0
        // Lose the 3rd frame phone -> watch once: the first attempt is incomplete.
        val faults = LinkFaults { dir, _ -> dir == Direction.PhoneToWatch && dropped++ == 2 }
        val ends = Ends(backgroundScope, faults)
        val got = mutableListOf<Any>()
        autoAckWatch(ends, got)
        val start = currentTime
        assertEquals(SendResult.Ok, ends.phone.send(notify))
        assertEquals(MessageChannel.ACK_TIMEOUT_MS, currentTime - start)
        assertEquals("applied exactly once", 1, got.size)
        assertEquals(listOf(LinkEvent.Retry(0, 1)), ends.events.filterIsInstance<LinkEvent.Retry>())
        ends.close()
    }

    @Test
    fun lostAckMeansRetryButNoDoubleApply() = runTest {
        var acksDropped = 0
        // Drop the watch's first ack: the phone resends, the watch sees a duplicate id.
        val faults = LinkFaults { dir, frame ->
            dir == Direction.WatchToPhone && frame.decodeToString().contains("\"ack\"") && acksDropped++ == 0
        }
        val ends = Ends(backgroundScope, faults, mtu = 247)
        val got = mutableListOf<Any>()
        autoAckWatch(ends, got)
        assertEquals(SendResult.Ok, ends.phone.send(notify))
        assertEquals(1, got.size)
        ends.close()
    }

    @Test
    fun givesUpAfterThreeRetries() = runTest {
        val ends = Ends(backgroundScope, LinkFaults { dir, _ -> dir == Direction.PhoneToWatch })
        val start = currentTime
        assertEquals(SendResult.TimedOut, ends.phone.send(notify))
        assertEquals(4 * MessageChannel.ACK_TIMEOUT_MS, currentTime - start)
        assertEquals(3, ends.events.filterIsInstance<LinkEvent.Retry>().size)
        ends.close()
    }

    @Test
    fun slowLinkWithinTimeoutNeedsNoRetry() = runTest {
        // 23-byte MTU, 6 frames each way at 100 ms per frame: about 0.6 s + ack.
        val ends = Ends(backgroundScope, LinkFaults(frameDelayMs = 100))
        val got = mutableListOf<Any>()
        autoAckWatch(ends, got)
        assertEquals(SendResult.Ok, ends.phone.send(notify))
        assertTrue(ends.events.none { it is LinkEvent.Retry })
        ends.close()
    }

    @Test
    fun linkSlowerThanTimeoutRetriesThenSucceeds() = runTest {
        // Each frame takes 500 ms: 6 frames + 2-frame ack = 4 s > 2 s timeout.
        val ends = Ends(backgroundScope, LinkFaults(frameDelayMs = 500))
        val got = mutableListOf<Any>()
        autoAckWatch(ends, got)
        assertEquals(SendResult.Ok, ends.phone.send(notify))
        assertEquals("duplicates suppressed", 1, got.size)
        assertTrue(ends.events.any { it is LinkEvent.Retry })
        ends.close()
    }

    @Test
    fun rejectionIsReportedWithTheError() = runTest {
        val ends = Ends(backgroundScope, LinkFaults.None)
        backgroundScope.launch {
            ends.phone.incoming.collect { ends.phone.respond(it, ok = false, err = Ack.ERR_HA_OFFLINE) }
        }
        val r = ends.watch.send(Command(0, "light.kitchen", CommandOp.Toggle))
        assertEquals(SendResult.Rejected(Ack.ERR_HA_OFFLINE), r)
        ends.close()
    }

    @Test
    fun pingGetsPong() = runTest {
        val ends = Ends(backgroundScope, LinkFaults.None)
        assertTrue(ends.phone.ping())
        ends.close()
        val dead = Ends(backgroundScope, LinkFaults { _, _ -> true })
        assertEquals(false, dead.phone.ping())
        dead.close()
    }

    @Test
    fun parallelSendsDoNotInterleaveFrames() = runTest {
        val ends = Ends(backgroundScope, LinkFaults(frameDelayMs = 10))
        val got = mutableListOf<Any>()
        autoAckWatch(ends, got)
        val results = (1..5).map { i ->
            async { ends.phone.send(StateUpdate(0, "light.l$i", on = true, bri = i * 10)) }
        }
        assertTrue(results.all { it.await() == SendResult.Ok })
        assertEquals(5, got.size)
        assertTrue(ends.events.none { it is LinkEvent.FrameRejected })
        ends.close()
    }

    @Test
    fun garbageWithAnIdIsRejectedWithAnAck() = runTest {
        val ends = Ends(backgroundScope, LinkFaults.None, mtu = 247)
        // Write a raw frame of an unknown type from the watch side.
        backgroundScope.launch {
            FrameEncoder.encode("""{"t":"dance","id":77}""".encodeToByteArray(), 247).forEach {
                ends.pipe.watch.write(it)
            }
        }
        runCurrent()
        assertTrue(ends.events.any { it is LinkEvent.BadMessage })
        ends.close()
    }

    @Test
    fun incomingFlowSeesEachMessageOnce() = runTest {
        val ends = Ends(backgroundScope, LinkFaults.None)
        ends.phone.incoming.test {
            backgroundScope.launch { ends.watch.send(Command(0, "light.a", CommandOp.Toggle)) }
            val cmd = awaitItem()
            ends.phone.respond(cmd, ok = true)
            expectNoEvents()
        }
        ends.close()
    }
}
