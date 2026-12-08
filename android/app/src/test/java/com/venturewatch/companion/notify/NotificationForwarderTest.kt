package com.venturewatch.companion.notify

import com.venturewatch.ha.HaEvent
import com.venturewatch.protocol.Ack
import com.venturewatch.protocol.Notify
import com.venturewatch.protocol.NotifyClear
import com.venturewatch.protocol.WatchMessage
import com.venturewatch.transport.SendResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NotificationForwarderTest {
    private val events = Channel<HaEvent>(Channel.UNLIMITED)
    private val link = MutableStateFlow(false)
    private val sent = mutableListOf<WatchMessage>()
    private var reply: (WatchMessage) -> SendResult = { SendResult.Ok }
    private var now = 0L

    private fun TestScope.forwarder() = NotificationForwarder(
        backgroundScope,
        events.receiveAsFlow(),
        send = {
            sent += it
            reply(it)
        },
        linkUp = link,
        clockMs = { now }
    ).also {
        it.start()
        runCurrent()
    }

    private fun event(title: String, tag: String? = null) = HaEvent(
        NotifyMapping.EVENT_TYPE,
        JsonObject(
            buildMap {
                put("title", JsonPrimitive(title))
                put("message", JsonPrimitive("m"))
                tag?.let { put("tag", JsonPrimitive(it)) }
            }
        ),
        null
    )

    private fun titles() = sent.filterIsInstance<Notify>().map { it.title }

    @Test
    fun readyWatchGetsItAtOnce() = runTest {
        val f = forwarder()
        link.value = true
        f.onWatchReady()
        events.send(event("Front door"))
        runCurrent()
        assertEquals(listOf("Front door"), titles())
    }

    @Test
    fun anExceptionDoesNotStopLaterNotifications() = runTest {
        val f = forwarder()
        link.value = true
        f.onWatchReady()
        reply =
            { if ((it as? Notify)?.title == "Boom") throw IllegalStateException("transport broke") else SendResult.Ok }
        events.send(event("Boom"))
        runCurrent()
        reply = { SendResult.Ok }
        events.send(event("Still works"))
        runCurrent()
        assertEquals("Still works", titles().last())
    }

    @Test
    fun offlineQueuesThenFlushesInOrderOnReady() = runTest {
        val f = forwarder()
        events.send(event("a"))
        events.send(event("door 1", "door"))
        events.send(event("b"))
        events.send(event("door 2", "door"))
        runCurrent()
        assertEquals(emptyList<String>(), titles())
        assertEquals(3, f.queuedCount())

        link.value = true
        f.onWatchReady()
        assertEquals(listOf("a", "b", "door 2"), titles())
        assertEquals(0, f.queuedCount())
    }

    @Test
    fun expiredOnesAreDroppedBeforeReconnect() = runTest {
        val f = forwarder()
        events.send(event("old"))
        runCurrent()
        now += 31 * 60_000L
        events.send(event("new"))
        runCurrent()
        f.onWatchReady()
        assertEquals(listOf("new"), titles())
    }

    @Test
    fun unconfirmedStayQueuedForTheNextConnection() = runTest {
        val f = forwarder()
        reply = { SendResult.TimedOut }
        f.onWatchReady()
        events.send(event("a"))
        events.send(event("b"))
        runCurrent()
        assertEquals(listOf("a"), titles()) // stops at the first failure, keeps order
        link.value = false
        runCurrent()

        reply = { SendResult.Ok }
        sent.clear()
        link.value = true
        f.onWatchReady()
        assertEquals(listOf("a", "b"), titles())
    }

    @Test
    fun busyKeepsButBadFieldDrops() = runTest {
        val f = forwarder()
        reply = { SendResult.Rejected(Ack.ERR_BUSY) }
        f.onWatchReady()
        events.send(event("x"))
        runCurrent()
        assertEquals(1, f.queuedCount())
        reply = { SendResult.Rejected(Ack.ERR_BAD_FIELD) }
        f.onWatchReady()
        assertEquals(0, f.queuedCount())
    }

    @Test
    fun clearRemovesFromQueueAndTellsTheWatch() = runTest {
        val f = forwarder()
        events.send(event("door", "door"))
        events.send(
            HaEvent(
                NotifyMapping.EVENT_TYPE,
                JsonObject(
                    mapOf(
                        "clear" to JsonPrimitive(true),
                        "tag" to JsonPrimitive("door")
                    )
                ),
                null
            )
        )
        runCurrent()
        assertEquals(0, f.queuedCount())
        link.value = true
        f.onWatchReady()
        events.send(
            HaEvent(
                NotifyMapping.EVENT_TYPE,
                JsonObject(
                    mapOf(
                        "clear" to JsonPrimitive(true),
                        "tag" to JsonPrimitive("door")
                    )
                ),
                null
            )
        )
        runCurrent()
        assertEquals(listOf<WatchMessage>(NotifyClear(0, "door")), sent)
    }
}
