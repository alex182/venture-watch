package com.venturewatch.ha

import app.cash.turbine.test
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HaWebSocketClientTest {
    private val ha = FakeHaServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val fast = HaClientConfig(
        commandTimeoutMs = 2_000,
        authTimeoutMs = 2_000,
        pingIntervalMs = 60_000,
        pongTimeoutMs = 300,
        backoffBaseMs = 20,
        backoffMaxMs = 100
    )
    private val client = HaWebSocketClient(OkHttpClient(), scope, fast)

    @After
    fun tearDown() {
        client.stop()
        scope.cancel()
        ha.close()
    }

    private fun awaitState(expected: HaConnectionState) = runBlocking {
        withTimeout(5_000) { client.state.first { it == expected } }
    }

    private fun light(id: String, state: String, brightness: Int?) = buildJsonObject {
        put("entity_id", id)
        put("state", state)
        putJsonObject("attributes") {
            put("friendly_name", id.removePrefix("light.").replaceFirstChar { it.uppercase() })
            if (brightness != null) put("brightness", brightness)
            putJsonArray("supported_color_modes") { add(JsonPrimitive("brightness")) }
        }
    }

    @Test
    fun webSocketUrlFromBaseUrl() {
        assertEquals("ws://ha:8123/api/websocket", HaWebSocketClient.webSocketUrl("http://ha:8123/"))
        assertEquals("wss://ha.example.com/api/websocket", HaWebSocketClient.webSocketUrl("https://ha.example.com"))
    }

    @Test
    fun authSuccessSendsTokenAndConnects() {
        client.start(ha.baseUrl, "good-token")
        awaitState(HaConnectionState.Connected)
        assertEquals("good-token", ha.commands("auth").single()["access_token"]!!.jsonPrimitive.content)
    }

    @Test
    fun authFailureStopsWithoutRetrying() = runBlocking {
        client.start(ha.baseUrl, "wrong")
        val state = withTimeout(5_000) { client.state.first { it is HaConnectionState.AuthFailed } }
        assertEquals("Invalid access token or password", (state as HaConnectionState.AuthFailed).reason)
        delay(300) // several backoff periods
        assertEquals(1, ha.connections.get())
    }

    @Test
    fun repliesAreMatchedToCommandsById() = runBlocking {
        // Hold the get_states reply until call_service has been answered, so replies arrive out of order.
        var heldStatesId: Int? = null
        ha.states = JsonArray(listOf(light("light.kitchen", "on", 128)))
        ha.handler = { server, msg ->
            val id = msg["id"]!!.jsonPrimitive.int
            when (msg["type"]!!.jsonPrimitive.content) {
                "get_states" -> {
                    heldStatesId = id
                    null
                }

                "call_service" -> {
                    server.send(server.result(id, buildJsonObject { put("which", "service") }))
                    server.send(server.result(heldStatesId!!, server.states))
                    null
                }

                else -> server.result(id)
            }
        }
        client.start(ha.baseUrl, "good-token")
        awaitState(HaConnectionState.Connected)
        val states = async { client.getStates() }
        withTimeout(2_000) { while (heldStatesId == null) delay(10) }
        val service = client.command(
            "call_service",
            buildJsonObject {
                put("domain", "light")
                put("service", "toggle")
            }
        )
        assertEquals("service", service!!.jsonObject["which"]!!.jsonPrimitive.content)
        val list = states.await()
        assertEquals(listOf("light.kitchen"), list.map { it.entityId })
        assertEquals(128, list.single().brightness)
        assertTrue(list.single().isDimmable)
    }

    @Test
    fun callServiceSendsDomainServiceTargetAndData() = runBlocking {
        client.start(ha.baseUrl, "good-token")
        awaitState(HaConnectionState.Connected)
        client.callService(
            "light",
            "turn_on",
            buildJsonObject { put("brightness_pct", 50) },
            ServiceTarget("light.kitchen")
        )
        val sent = ha.commands("call_service").single()
        assertEquals("light", sent["domain"]!!.jsonPrimitive.content)
        assertEquals("turn_on", sent["service"]!!.jsonPrimitive.content)
        assertEquals(50, sent["service_data"]!!.jsonObject["brightness_pct"]!!.jsonPrimitive.int)
        assertEquals(
            "light.kitchen",
            sent["target"]!!.jsonObject["entity_id"]!!.jsonArray.single().jsonPrimitive.content
        )
    }

    @Test
    fun commandErrorsBecomeExceptionsAndOfflineCommandsFailFast() = runBlocking {
        try {
            client.command("get_states")
            error("expected HaNotConnectedException")
        } catch (_: HaNotConnectedException) {
        }
        client.start(ha.baseUrl, "good-token")
        awaitState(HaConnectionState.Connected)
        try {
            client.command("fail")
            error("expected HaCommandException")
        } catch (e: HaCommandException) {
            assertEquals("not_found", e.code)
        }
    }

    @Test
    fun subscribedEventsAreDeliveredAndParsed() = runBlocking {
        client.start(ha.baseUrl, "good-token")
        awaitState(HaConnectionState.Connected)
        client.subscribeEvents("state_changed").test(timeout = 5.seconds) {
            withTimeout(2_000) { while (ha.subscriptionIds["state_changed"] == null) delay(10) }
            ha.pushEvent(
                "state_changed",
                buildJsonObject {
                    put("entity_id", "light.porch")
                    put("old_state", light("light.porch", "off", null))
                    put("new_state", light("light.porch", "on", 255))
                }
            )
            val change = awaitItem().asStateChanged()!!
            assertEquals("light.porch", change.entityId)
            assertEquals(false, change.oldState!!.isOn)
            assertEquals(255, change.newState!!.brightness)
        }
    }

    @Test
    fun reconnectsAndResubscribesAfterDrop() = runBlocking {
        client.start(ha.baseUrl, "good-token")
        awaitState(HaConnectionState.Connected)
        client.subscribeEvents("venture_watch_notify").test(timeout = 5.seconds) {
            withTimeout(2_000) { while (ha.subscriptionIds["venture_watch_notify"] == null) delay(10) }

            ha.drop()
            // The client must subscribe again on the new connection by itself.
            withTimeout(5_000) { while (ha.commands("subscribe_events").size < 2) delay(10) }
            withTimeout(2_000) { while (ha.subscriptionIds["venture_watch_notify"] == null) delay(10) }
            assertEquals(2, ha.connections.get())

            ha.pushEvent("venture_watch_notify", buildJsonObject { put("title", "After reconnect") })
            assertEquals("After reconnect", awaitItem().data["title"]!!.jsonPrimitive.content)
        }
    }

    private fun failSubscribes(count: Int) {
        val left = java.util.concurrent.atomic.AtomicInteger(count)
        ha.handler = { server, msg ->
            if (msg["type"]!!.jsonPrimitive.content == "subscribe_events" && left.getAndDecrement() > 0) {
                server.defaultAnswer(
                    buildJsonObject {
                        put("id", msg["id"]!!)
                        put("type", "fail")
                    }
                )
            } else {
                server.defaultAnswer(msg)
            }
        }
    }

    @Test
    fun failedSubscribeIsRetriedOnTheSameConnection() = runBlocking {
        val errors = java.util.concurrent.CopyOnWriteArrayList<String>()
        val c = HaWebSocketClient(OkHttpClient(), scope, fast, onError = { errors += it })
        try {
            failSubscribes(1)
            c.start(ha.baseUrl, "good-token")
            c.subscribeEvents("venture_watch_notify").test(timeout = 5.seconds) {
                withTimeout(3_000) { while (ha.subscriptionIds["venture_watch_notify"] == null) delay(10) }
                assertEquals(1, ha.connections.get())
                ha.pushEvent("venture_watch_notify", buildJsonObject { put("title", "After retry") })
                assertEquals("After retry", awaitItem().data["title"]!!.jsonPrimitive.content)
            }
            assertEquals(1, errors.size)
            assertTrue(errors.single().contains("venture_watch_notify"))
        } finally {
            c.stop()
        }
    }

    @Test
    fun subscribeThatKeepsFailingReconnects() = runBlocking {
        val errors = java.util.concurrent.CopyOnWriteArrayList<String>()
        val c = HaWebSocketClient(OkHttpClient(), scope, fast, onError = { errors += it })
        try {
            failSubscribes(HaWebSocketClient.SUBSCRIBE_ATTEMPTS)
            c.start(ha.baseUrl, "good-token")
            c.subscribeEvents("venture_watch_notify").test(timeout = 5.seconds) {
                withTimeout(3_000) { while (ha.subscriptionIds["venture_watch_notify"] == null) delay(10) }
                assertEquals(2, ha.connections.get())
                ha.pushEvent("venture_watch_notify", buildJsonObject { put("title", "After reconnect") })
                assertEquals("After reconnect", awaitItem().data["title"]!!.jsonPrimitive.content)
            }
            assertTrue(errors.any { "reconnecting" in it })
        } finally {
            c.stop()
        }
    }

    @Test
    fun missingPongTriggersReconnect() {
        val pingy = HaWebSocketClient(OkHttpClient(), scope, fast.copy(pingIntervalMs = 100, pongTimeoutMs = 150))
        try {
            ha.answerPings = false
            pingy.start(ha.baseUrl, "good-token")
            runBlocking { withTimeout(5_000) { while (ha.connections.get() < 2) delay(10) } }
            assertTrue(ha.commands("ping").isNotEmpty())
        } finally {
            pingy.stop()
        }
    }

    @Test
    fun backoffGrowsAndIsCapped() {
        val c = HaWebSocketClient(
            OkHttpClient(),
            scope,
            HaClientConfig(backoffBaseMs = 1_000, backoffMaxMs = 60_000, random = Random(42))
        )
        for (attempt in 0..30) {
            val exp = minOf(60_000L, 1_000L shl minOf(attempt, 20))
            val d = c.backoffDelayMs(attempt)
            assertTrue("attempt $attempt: $d", d in exp / 2..exp)
        }
    }
}
