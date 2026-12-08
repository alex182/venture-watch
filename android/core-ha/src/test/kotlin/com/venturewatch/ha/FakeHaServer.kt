package com.venturewatch.ha

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/** Speaks enough of the HA WebSocket protocol for client tests. */
class FakeHaServer(private val validToken: String = "good-token") : AutoCloseable {
    val server = MockWebServer()
    val received = CopyOnWriteArrayList<JsonObject>()
    val connections = AtomicInteger()

    @Volatile var socket: WebSocket? = null

    @Volatile var answerPings = true

    /** Override to answer a command differently; return null to not answer (yet). */
    @Volatile var handler: (FakeHaServer, JsonObject) -> JsonObject? = { _, msg -> defaultAnswer(msg) }

    /** subscribe_events ids by event type, for the current connection. */
    val subscriptionIds = java.util.concurrent.ConcurrentHashMap<String, Int>()

    var states: JsonArray = JsonArray(emptyList())

    init {
        repeat(20) { server.enqueue(MockResponse.Builder().webSocketUpgrade(listener()).build()) }
        server.start()
    }

    val baseUrl: String get() = server.url("/").toString().trimEnd('/')

    fun send(msg: JsonObject) {
        socket?.send(msg.toString())
    }

    fun pushEvent(eventType: String, data: JsonObject) {
        val id = subscriptionIds[eventType] ?: error("client not subscribed to $eventType")
        send(
            buildJsonObject {
                put("id", id)
                put("type", "event")
                putJsonObject("event") {
                    put("event_type", eventType)
                    put("data", data)
                    put("time_fired", "2026-12-08T12:00:00+00:00")
                }
            }
        )
    }

    /** Ends the current connection (server-side sockets can't cancel(); a close frame is enough). */
    fun drop() {
        socket?.close(1001, "going away")
    }

    fun commands(type: String) = received.filter { it["type"]?.jsonPrimitive?.content == type }

    fun result(id: Int, result: JsonElement = JsonNull) = buildJsonObject {
        put("id", id)
        put("type", "result")
        put("success", true)
        put("result", result)
    }

    private fun defaultAnswer(msg: JsonObject): JsonObject? {
        val id = msg["id"]!!.jsonPrimitive.int
        return when (msg["type"]!!.jsonPrimitive.content) {
            "ping" -> if (answerPings) {
                buildJsonObject {
                    put("id", id)
                    put("type", "pong")
                }
            } else {
                null
            }

            "subscribe_events" -> {
                subscriptionIds[msg["event_type"]!!.jsonPrimitive.content] = id
                result(id)
            }

            "get_states" -> result(id, states)

            "call_service" -> result(id, buildJsonObject { putJsonObject("context") { put("id", "ctx") } })

            "fail" -> buildJsonObject {
                put("id", id)
                put("type", "result")
                put("success", false)
                putJsonObject("error") {
                    put("code", "not_found")
                    put("message", "Service not found.")
                }
            }

            else -> result(id)
        }
    }

    private fun listener() = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            // Reset per-connection state before announcing the connection.
            subscriptionIds.clear()
            socket = webSocket
            connections.incrementAndGet()
            webSocket.send("""{"type":"auth_required","ha_version":"2026.12.1"}""")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val msg = Json.parseToJsonElement(text).jsonObject
            received += msg
            if (msg["type"]?.jsonPrimitive?.content == "auth") {
                val ok = msg["access_token"]?.jsonPrimitive?.content == validToken
                webSocket.send(
                    if (ok) {
                        """{"type":"auth_ok","ha_version":"2026.12.1"}"""
                    } else {
                        """{"type":"auth_invalid","message":"Invalid access token or password"}"""
                    }
                )
                return
            }
            handler(this@FakeHaServer, msg)?.let { webSocket.send(it.toString()) }
        }
    }

    override fun close() {
        socket?.close(1001, null)
        server.close()
    }
}
