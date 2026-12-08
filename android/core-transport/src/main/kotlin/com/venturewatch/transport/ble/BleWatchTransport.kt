package com.venturewatch.transport.ble

import com.venturewatch.protocol.WatchGatt
import com.venturewatch.protocol.WatchMessage
import com.venturewatch.transport.FrameLink
import com.venturewatch.transport.HandshakeResult
import com.venturewatch.transport.LinkEvent
import com.venturewatch.transport.MessageChannel
import com.venturewatch.transport.PhoneSession
import com.venturewatch.transport.SendResult
import com.venturewatch.transport.WatchInfo
import com.venturewatch.transport.WatchLinkState
import com.venturewatch.transport.WatchTarget
import com.venturewatch.transport.WatchTransport
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Creates a [GattClient] for [address] whose callbacks go to [onEvent]. */
fun interface GattFactory {
    fun create(address: String, onEvent: (GattEvent) -> Unit): GattClient
}

/** What the `INFO` characteristic says (docs/protocol.md §2). */
data class InfoCharacteristic(val v: Int?, val fw: String?, val bat: Int?) {
    companion object {
        fun parse(bytes: ByteArray): InfoCharacteristic = try {
            val o = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
            InfoCharacteristic(
                v = o["v"]?.jsonPrimitive?.intOrNull,
                fw = o["fw"]?.jsonPrimitive?.content,
                bat = o["bat"]?.jsonPrimitive?.intOrNull?.takeIf { it in 0..100 }
            )
        } catch (_: Exception) {
            InfoCharacteristic(null, null, null)
        }
    }
}

/**
 * [WatchTransport] over BLE (docs/protocol.md §6). Runs the connection sequence, keeps
 * reconnecting with backoff until [disconnect], and carries frames over `RX`/`TX`.
 * No Android types here: the Android side is [GattFactory] (see AndroidGattClient).
 */
class BleWatchTransport(
    private val scope: CoroutineScope,
    private val gattFactory: GattFactory,
    private val random: Random = Random.Default,
    private val ackTimeoutMs: Long = MessageChannel.ACK_TIMEOUT_MS,
    private val connectTimeoutMs: Long = CONNECT_TIMEOUT_MS,
    private val pingIntervalMs: Long = PING_INTERVAL_MS,
    private val onEvent: (LinkEvent) -> Unit = {},
    /** Diagnostics for the log screen (T14): "MTU 247", "bonding", ... */
    private val onLog: (String) -> Unit = {}
) : WatchTransport {
    private val _state = MutableStateFlow<WatchLinkState>(WatchLinkState.Disconnected)
    override val state: StateFlow<WatchLinkState> = _state.asStateFlow()

    private val _incoming = Channel<WatchMessage>(Channel.UNLIMITED)
    override val incoming: Flow<WatchMessage> = _incoming.receiveAsFlow()

    @Volatile private var session: PhoneSession? = null
    private var loop: Job? = null

    /** The MTU of the current connection, for diagnostics. */
    @Volatile var mtu: Int = WatchGatt.DEFAULT_MTU
        private set

    override suspend fun connect(target: WatchTarget) {
        require(target is WatchTarget.Ble) { "BLE transport needs a BLE target" }
        disconnect()
        loop = scope.launch { connectionLoop(target.address) }
        // Return once the first attempt has an outcome.
        state.first { it is WatchLinkState.Connected || it is WatchLinkState.Failed }
    }

    override suspend fun disconnect() {
        loop?.let {
            it.cancel()
            it.join()
        }
        loop = null
        _state.value = WatchLinkState.Disconnected
    }

    override suspend fun send(msg: WatchMessage): SendResult {
        if (_state.value !is WatchLinkState.Connected) return SendResult.NotConnected
        return session?.channel?.send(msg) ?: SendResult.NotConnected
    }

    override suspend fun respond(to: WatchMessage, ok: Boolean, err: String?) {
        session?.channel?.respond(to, ok, err)
    }

    private suspend fun connectionLoop(address: String) {
        var attempt = 0
        while (true) {
            _state.value = WatchLinkState.Connecting
            val outcome = try {
                runConnection(address) { attempt = 0 }
            } catch (e: CancellationException) {
                throw e
            } catch (e: GattException) {
                if (e.permanent) {
                    onLog("giving up: ${e.reason}")
                    _state.value = WatchLinkState.Failed(e.reason)
                    return
                }
                e.reason
            } catch (e: Exception) {
                e.message ?: e.toString()
            }
            val wait = backoffDelayMs(attempt++)
            val seconds = (wait + 999) / 1000
            onLog("link down: $outcome; retry in $seconds s")
            _state.value =
                WatchLinkState.Failed(
                    "$outcome Trying again in $seconds ${if (seconds == 1L) "second" else "seconds"}."
                )
            delay(wait)
        }
    }

    /** One connection, from connectGatt to link loss. Returns why it ended. */
    private suspend fun runConnection(address: String, onConnected: () -> Unit): String = coroutineScope {
        val events = Channel<GattEvent>(Channel.UNLIMITED)
        val client = gattFactory.create(address) { events.trySend(it) }
        val queue = GattQueue(client)
        val frames = Channel<ByteArray>(Channel.UNLIMITED)
        val lost = CompletableDeferred<String>()
        val bonded = MutableStateFlow(false)
        val bonding = MutableStateFlow(false)
        val connScope = this

        val eventLoop = launch {
            for (e in events) {
                when (e) {
                    is GattEvent.Notification -> if (e.uuid == WatchGatt.TX) frames.send(e.value)

                    is GattEvent.ConnectionChanged -> if (!e.connected) {
                        queue.onEvent(e) // a failed connect attempt answers the connect operation
                        lost.complete("Link lost (status ${e.status}).")
                        queue.failPending("link lost")
                    } else {
                        queue.onEvent(e)
                    }

                    is GattEvent.BondStateChanged -> {
                        bonded.value = e.bonded
                        bonding.value = e.bonding
                        if (e.bonding) onLog("pairing started")
                    }

                    else -> queue.onEvent(e)
                }
            }
        }

        /**
         * Runs [op]; if the watch wants an encrypted link, bonds and tries once more.
         * Android often starts pairing by itself and holds the operation until the user
         * confirms, so a timeout while bonding is in progress means "wait for the user".
         */
        suspend fun <T> withBonding(op: suspend () -> T): T = try {
            op()
        } catch (e: GattException) {
            val askedForEncryption = e.status != null && GattClient.needsBonding(e.status)
            if (!askedForEncryption && !bonding.value) throw e
            if (!client.isBonded()) {
                onLog("watch requires encryption: waiting for pairing")
                _state.value = WatchLinkState.Pairing
                if (!bonding.value &&
                    !client.createBond()
                ) {
                    throw GattException("bond", null, "Could not start pairing.")
                }
                withTimeoutOrNull(BOND_TIMEOUT_MS) { bonded.first { it } }
                    ?: throw GattException("bond", null, "Pairing was not confirmed.")
                _state.value = WatchLinkState.Connecting
            }
            op()
        }

        try {
            val connected = queue.run(
                "connect",
                client::connect,
                { e -> e as? GattEvent.ConnectionChanged },
                connectTimeoutMs
            )
            if (!connected.connected) {
                throw GattException(
                    "connect",
                    connected.status,
                    "Could not connect (status ${connected.status})."
                )
            }
            bonded.value = client.isBonded()

            mtu = queue.requestMtu(WatchGatt.REQUESTED_MTU) ?: WatchGatt.DEFAULT_MTU
            onLog("connected, MTU $mtu")
            queue.discoverServices()
            for (c in listOf(WatchGatt.RX, WatchGatt.TX, WatchGatt.INFO)) {
                if (!client.hasCharacteristic(
                        c
                    )
                ) {
                    throw GattException("discover", null, "This device is not a Venture Watch.", permanent = true)
                }
            }
            withBonding { queue.enableNotifications(WatchGatt.TX) }
            val info = InfoCharacteristic.parse(withBonding { queue.read(WatchGatt.INFO) })

            val link = object : FrameLink {
                override val mtu: Int get() = this@BleWatchTransport.mtu
                override val frames: Flow<ByteArray> = frames.receiveAsFlow()

                override suspend fun write(frame: ByteArray) = queue.write(WatchGatt.RX, frame, withResponse = false)
            }
            val s = PhoneSession(link, connScope, _incoming, ackTimeoutMs, onEvent)
            session = s
            when (val r = s.handshake()) {
                is HandshakeResult.Failed -> throw GattException(
                    "hello",
                    null,
                    r.reason,
                    permanent = r.reason.contains("protocol")
                )

                is HandshakeResult.Ok -> {
                    onConnected()
                    _state.value = WatchLinkState.Connected(
                        WatchInfo(r.watch.name, r.watch.v, info.fw, info.bat, r.watch.caps)
                    )
                }
            }
            launch { keepAlive(s, lost) }
            lost.await()
        } finally {
            session = null
            withContext(NonCancellable) {
                client.disconnect()
                client.close()
            }
            events.close()
            frames.close()
            // Session reader, ping loop, event loop: all belong to this connection.
            connScope.coroutineContext[Job]?.children?.forEach { it.cancel() }
        }
    }

    private suspend fun keepAlive(s: PhoneSession, lost: CompletableDeferred<String>) {
        var missed = 0
        while (true) {
            delay(pingIntervalMs)
            missed = if (s.channel.ping()) 0 else missed + 1
            if (missed >= 3) {
                lost.complete("Watch stopped answering.")
                return
            }
        }
    }

    /** 1 s, 2 s, 4 s ... up to 60 s, with equal jitter. */
    fun backoffDelayMs(attempt: Int): Long {
        val cap = minOf(MAX_BACKOFF_MS, 1_000L shl minOf(attempt, 6))
        return cap / 2 + random.nextLong(cap / 2 + 1)
    }

    companion object {
        const val CONNECT_TIMEOUT_MS = 15_000L
        const val BOND_TIMEOUT_MS = 60_000L
        const val PING_INTERVAL_MS = 30_000L
        const val MAX_BACKOFF_MS = 60_000L
    }
}
