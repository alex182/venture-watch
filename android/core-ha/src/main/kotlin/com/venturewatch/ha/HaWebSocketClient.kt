package com.venturewatch.ha

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

data class HaClientConfig(
    val commandTimeoutMs: Long = 10_000,
    val authTimeoutMs: Long = 10_000,
    val pingIntervalMs: Long = 30_000,
    val pongTimeoutMs: Long = 10_000,
    val backoffBaseMs: Long = 1_000,
    val backoffMaxMs: Long = 60_000,
    val random: Random = Random.Default
)

/**
 * Home Assistant WebSocket API client.
 *
 * Message formats checked against HA 2026.12.1 (components/websocket_api):
 * auth_required -> {type: auth, access_token} -> auth_ok | auth_invalid; commands carry a
 * numeric `id` and are answered by {id, type: result, success, result | error{code,message}};
 * events arrive as {id: <subscription id>, type: event, event}. Message coalescing is never
 * requested, but JSON arrays are still handled.
 *
 * After [start], the client keeps reconnecting with exponential backoff and jitter until [stop]
 * or until the token is rejected ([HaConnectionState.AuthFailed]). Active [subscribeEvents]
 * flows are re-subscribed on every new connection. The token is never logged.
 */
class HaWebSocketClient(
    private val http: OkHttpClient,
    private val scope: CoroutineScope,
    private val config: HaClientConfig = HaClientConfig(),
    /** Problems the user can't see otherwise, for the app's log. Never contains the token. */
    private val onError: (String) -> Unit = {}
) {
    private val _state = MutableStateFlow<HaConnectionState>(HaConnectionState.Disconnected)
    val state: StateFlow<HaConnectionState> = _state.asStateFlow()

    private val json = Json { ignoreUnknownKeys = true }
    private val nextId = AtomicInteger(1)
    private val sendLock = Any()
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<JsonObject>>()

    private class Subscription(val eventType: String) {
        val events = Channel<HaEvent>(capacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)

        @Volatile var haId: Int? = null

        @Volatile var generation: Long = -1
    }

    private val subscriptions = ConcurrentHashMap<Long, Subscription>()
    private val subscriptionKeys = AtomicLong()
    private val generation = AtomicLong()

    @Volatile private var socket: WebSocket? = null
    private var loop: Job? = null

    /** Connects and keeps the connection alive. Calling it again restarts with the new details. */
    fun start(baseUrl: String, token: String) {
        stop()
        val url = webSocketUrl(baseUrl)
        loop = scope.launch { runLoop(url, token) }
    }

    fun stop() {
        loop?.cancel()
        loop = null
        socket?.close(1000, null)
        socket = null
        failPending()
        _state.value = HaConnectionState.Disconnected
    }

    /** Sends a command and returns its `result`. Throws [HaCommandException] or [HaNotConnectedException]. */
    suspend fun command(type: String, payload: JsonObject = JsonObject(emptyMap())): JsonElement? {
        if (_state.value != HaConnectionState.Connected) throw HaNotConnectedException()
        val reply = send(type, payload, config.commandTimeoutMs)
        if (reply["success"].bool() == true) return reply["result"]
        val error = reply["error"] as? JsonObject
        throw HaCommandException(error?.get("code").string() ?: "unknown_error", error?.get("message").string() ?: "")
    }

    suspend fun getStates(): List<EntityState> =
        (command("get_states") as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let(EntityState::fromJson) }

    suspend fun callService(
        domain: String,
        service: String,
        data: JsonObject = JsonObject(emptyMap()),
        target: ServiceTarget? = null
    ) {
        command(
            "call_service",
            buildJsonObject {
                put("domain", domain)
                put("service", service)
                if (data.isNotEmpty()) put("service_data", data)
                if (target != null) {
                    putJsonObject("target") {
                        putJsonArray("entity_id") { target.entityIds.forEach { add(JsonPrimitive(it)) } }
                    }
                }
            }
        )
    }

    /**
     * Calls a service that returns data (`return_response`), e.g. `weather.get_forecasts`.
     * Returns the `response` object: for get_forecasts, entity id -> `{"forecast": [...]}`.
     */
    suspend fun callServiceForResponse(
        domain: String,
        service: String,
        data: JsonObject,
        target: ServiceTarget
    ): JsonObject? {
        val result = command(
            "call_service",
            buildJsonObject {
                put("domain", domain)
                put("service", service)
                put("service_data", data)
                putJsonObject("target") {
                    putJsonArray("entity_id") { target.entityIds.forEach { add(JsonPrimitive(it)) } }
                }
                put("return_response", true)
            }
        )
        return (result as? JsonObject)?.get("response") as? JsonObject
    }

    /**
     * Events of [eventType] for as long as the flow is collected, across reconnects.
     * Unsubscribes from HA when collection stops.
     */
    fun subscribeEvents(eventType: String): Flow<HaEvent> = flow {
        val key = subscriptionKeys.incrementAndGet()
        val sub = Subscription(eventType)
        subscriptions[key] = sub
        try {
            if (_state.value == HaConnectionState.Connected) {
                scope.launch { subscribe(sub, generation.get()) }
            }
            for (event in sub.events) emit(event)
        } finally {
            subscriptions.remove(key)
            sub.haId?.let { id ->
                scope.launch {
                    runCatching { command("unsubscribe_events", buildJsonObject { put("subscription", id) }) }
                }
            }
        }
    }

    /** Delay before reconnect attempt [attempt] (0-based): "equal jitter" exponential backoff. */
    internal fun backoffDelayMs(attempt: Int): Long {
        val exp = (config.backoffBaseMs shl attempt.coerceAtMost(20)).coerceAtMost(config.backoffMaxMs)
        return exp / 2 + config.random.nextLong(exp / 2 + 1)
    }

    private sealed interface Outcome {
        data object Dropped : Outcome

        data object DroppedAfterConnect : Outcome

        data class Rejected(val reason: String) : Outcome
    }

    private suspend fun runLoop(url: String, token: String) {
        var attempt = 0
        while (currentCoroutineContext().isActive) {
            _state.value = HaConnectionState.Connecting
            when (val outcome = runConnection(url, token)) {
                is Outcome.Rejected -> {
                    _state.value = HaConnectionState.AuthFailed(outcome.reason)
                    return
                }

                Outcome.DroppedAfterConnect -> attempt = 0

                Outcome.Dropped -> Unit
            }
            _state.value = HaConnectionState.Disconnected
            delay(backoffDelayMs(attempt++))
        }
    }

    private sealed interface WsEvent {
        data class Text(val text: String) : WsEvent

        data object Closed : WsEvent
    }

    private suspend fun runConnection(url: String, token: String): Outcome {
        val inbox = Channel<WsEvent>(Channel.UNLIMITED)
        val ws = http.newWebSocket(
            Request.Builder().url(url).build(),
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    inbox.trySend(WsEvent.Text(text))
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                    inbox.trySend(WsEvent.Closed)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    inbox.trySend(WsEvent.Closed)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    inbox.trySend(WsEvent.Closed)
                }
            }
        )
        socket = ws
        try {
            // Auth handshake.
            val first = receiveObject(inbox, config.authTimeoutMs) ?: return Outcome.Dropped
            if (first["type"].string() != "auth_required") return Outcome.Dropped
            _state.value = HaConnectionState.Authenticating
            ws.send(
                buildJsonObject {
                    put("type", "auth")
                    put("access_token", token)
                }.toString()
            )
            val authReply = receiveObject(inbox, config.authTimeoutMs) ?: return Outcome.Dropped
            when (authReply["type"].string()) {
                "auth_ok" -> Unit
                "auth_invalid" -> return Outcome.Rejected(authReply["message"].string() ?: "Invalid access token")
                else -> return Outcome.Dropped
            }

            val gen = generation.incrementAndGet()
            _state.value = HaConnectionState.Connected
            coroutineScope {
                subscriptions.values.forEach { sub -> launch { subscribe(sub, gen) } }
                val pinger = launch { pingLoop(ws) }
                for (event in inbox) {
                    if (event is WsEvent.Closed) break
                    dispatch((event as WsEvent.Text).text)
                }
                pinger.cancel()
                coroutineContext.cancel() // stop pending subscribe calls of this connection
            }
            return Outcome.DroppedAfterConnect
        } catch (e: kotlinx.coroutines.CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            return Outcome.DroppedAfterConnect
        } finally {
            ws.cancel()
            if (socket === ws) socket = null
            failPending()
            subscriptions.values.forEach { it.haId = null }
        }
    }

    private suspend fun receiveObject(inbox: Channel<WsEvent>, timeoutMs: Long): JsonObject? = try {
        withTimeout(timeoutMs) {
            when (val e = inbox.receive()) {
                is WsEvent.Text -> runCatching { json.parseToJsonElement(e.text) as? JsonObject }.getOrNull()
                WsEvent.Closed -> null
            }
        }
    } catch (_: TimeoutCancellationException) {
        null
    }

    private fun dispatch(text: String) {
        val element = runCatching { json.parseToJsonElement(text) }.getOrNull() ?: return
        val messages = if (element is JsonArray) {
            element.mapNotNull {
                it as? JsonObject
            }
        } else {
            listOfNotNull(element as? JsonObject)
        }
        for (msg in messages) {
            val id = msg["id"].int() ?: continue
            when (msg["type"].string()) {
                "result", "pong" -> pending.remove(id)?.complete(msg)

                "event" -> {
                    val sub = subscriptions.values.firstOrNull { it.haId == id } ?: continue
                    val event = msg["event"] as? JsonObject ?: continue
                    sub.events.trySend(
                        HaEvent(
                            eventType = event["event_type"].string() ?: sub.eventType,
                            data = event["data"] as? JsonObject ?: JsonObject(emptyMap()),
                            timeFired = event["time_fired"].string()
                        )
                    )
                }
            }
        }
    }

    /** Sends a raw message with a fresh id and waits for the reply with the same id. */
    private suspend fun send(type: String, payload: JsonObject, timeoutMs: Long): JsonObject {
        val ws = socket ?: throw HaNotConnectedException()
        val reply = CompletableDeferred<JsonObject>()
        var id = 0
        try {
            // Home Assistant refuses an id lower than one it has seen ("id_reuse"): taking the id
            // and queueing the message must happen together, or two callers can swap places.
            val queued = synchronized(sendLock) {
                id = nextId.getAndIncrement()
                pending[id] = reply
                val message = buildJsonObject {
                    put("id", id)
                    put("type", type)
                    payload.forEach { (k, v) -> put(k, v) }
                }
                ws.send(message.toString())
            }
            if (!queued) throw HaNotConnectedException()
            return withTimeout(timeoutMs) { reply.await() }
        } finally {
            pending.remove(id)
        }
    }

    /**
     * Subscribes [sub] on connection [gen]. A failed `subscribe_events` is retried; if it still fails,
     * the connection is dropped so the reconnect subscribes everything again. Without this, one lost
     * reply would leave the subscription silent for as long as the connection lasts.
     */
    private suspend fun subscribe(sub: Subscription, gen: Long) {
        synchronized(sub) {
            if (sub.generation == gen) return // already subscribed on this connection
            sub.generation = gen
        }
        for (attempt in 1..SUBSCRIBE_ATTEMPTS) {
            if (generation.get() != gen) return // that connection is gone; the next one subscribes again
            val reply = runCatching {
                send("subscribe_events", buildJsonObject { put("event_type", sub.eventType) }, config.commandTimeoutMs)
            }.getOrNull()
            if (!currentCoroutineContext().isActive) return
            if (reply?.get("success").bool() == true) {
                if (generation.get() == gen) sub.haId = reply?.get("id").int()
                return
            }
            if (generation.get() != gen) return
            onError("subscribing to ${sub.eventType} failed (attempt $attempt of $SUBSCRIBE_ATTEMPTS)")
            if (attempt < SUBSCRIBE_ATTEMPTS) delay(config.backoffBaseMs)
        }
        if (generation.get() == gen) {
            onError("could not subscribe to ${sub.eventType}; reconnecting")
            socket?.cancel()
        }
    }

    private suspend fun pingLoop(ws: WebSocket) {
        while (currentCoroutineContext().isActive) {
            delay(config.pingIntervalMs)
            try {
                send("ping", JsonObject(emptyMap()), config.pongTimeoutMs)
            } catch (_: TimeoutCancellationException) {
                ws.cancel() // no pong: treat the connection as dead and reconnect
                return
            } catch (_: HaNotConnectedException) {
                return
            }
        }
    }

    private fun failPending() {
        val waiting = pending.values.toList()
        pending.clear()
        waiting.forEach { it.completeExceptionally(HaNotConnectedException()) }
    }

    companion object {
        const val SUBSCRIBE_ATTEMPTS = 3

        /** `http://host:8123` -> `ws://host:8123/api/websocket` (https -> wss). */
        fun webSocketUrl(baseUrl: String): String {
            val base = baseUrl.trimEnd('/')
            val ws = when {
                base.startsWith("https://", ignoreCase = true) -> "wss://" + base.substring(8)
                base.startsWith("http://", ignoreCase = true) -> "ws://" + base.substring(7)
                else -> base
            }
            return "$ws/api/websocket"
        }
    }
}
