package com.venturewatch.transport.fake

import com.venturewatch.protocol.Hello
import com.venturewatch.protocol.WatchGatt
import com.venturewatch.protocol.WatchMessage
import com.venturewatch.transport.HandshakeResult
import com.venturewatch.transport.LinkEvent
import com.venturewatch.transport.MessageChannel
import com.venturewatch.transport.SendResult
import com.venturewatch.transport.WatchInfo
import com.venturewatch.transport.WatchLinkState
import com.venturewatch.transport.WatchTarget
import com.venturewatch.transport.WatchTransport
import com.venturewatch.transport.phoneHandshake
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * [WatchTransport] to a [SimulatedWatch] over an in-memory [FramePipe]. Frames, codec,
 * acks and retries are the real ones; only the radio is simulated.
 */
class FakeWatchTransport(
    private val scope: CoroutineScope,
    val watch: SimulatedWatch = SimulatedWatch(scope),
    /** Read on each connect, so the debug screen can change it. */
    var faults: LinkFaults = LinkFaults.None,
    var mtu: Int = WatchGatt.REQUESTED_MTU,
    private val ackTimeoutMs: Long = MessageChannel.ACK_TIMEOUT_MS,
    private val onEvent: (LinkEvent) -> Unit = {}
) : WatchTransport {
    private val _state = MutableStateFlow<WatchLinkState>(WatchLinkState.Disconnected)
    override val state: StateFlow<WatchLinkState> = _state.asStateFlow()

    private val _incoming = Channel<WatchMessage>(Channel.UNLIMITED)
    override val incoming: Flow<WatchMessage> = _incoming.receiveAsFlow()

    private val lock = Mutex()
    private var conn: Connection? = null

    private class Connection(val scope: CoroutineScope, val pipe: FramePipe, val channel: MessageChannel)

    override suspend fun connect(target: WatchTarget) {
        lock.withLock {
            if (conn != null) return
            _state.value = WatchLinkState.Connecting
            val connScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext.job))
            val pipe = FramePipe(connScope, faults, mtu)
            val channel = MessageChannel(pipe.phone, connScope, ackTimeoutMs = ackTimeoutMs, onEvent = onEvent)
            watch.attach(pipe.watch, connScope)
            conn = Connection(connScope, pipe, channel)
            val theirHello = CompletableDeferred<Hello>()
            connScope.launch {
                channel.incoming.collect { msg ->
                    if (msg is Hello) {
                        channel.respond(msg, ok = true)
                        theirHello.complete(msg)
                    } else {
                        _incoming.send(msg)
                    }
                }
            }
            when (val r = channel.phoneHandshake(theirHello)) {
                is HandshakeResult.Ok -> _state.value = WatchLinkState.Connected(
                    WatchInfo(r.watch.name, r.watch.v, watch.firmware, watch.battery, r.watch.caps)
                )

                is HandshakeResult.Failed -> {
                    tearDown()
                    _state.value = WatchLinkState.Failed(r.reason)
                }
            }
        }
    }

    override suspend fun disconnect() {
        lock.withLock {
            tearDown()
            _state.value = WatchLinkState.Disconnected
        }
    }

    /** Like walking out of range: the link just drops. */
    fun simulateLinkLoss() {
        scope.launch { disconnect() }
    }

    private fun tearDown() {
        val c = conn ?: return
        conn = null
        c.channel.close()
        watch.detach()
        c.pipe.close()
        c.scope.cancel()
    }

    override suspend fun send(msg: WatchMessage): SendResult {
        if (_state.value !is WatchLinkState.Connected) return SendResult.NotConnected
        return conn?.channel?.send(msg) ?: SendResult.NotConnected
    }

    override suspend fun respond(to: WatchMessage, ok: Boolean, err: String?) {
        conn?.channel?.respond(to, ok, err)
    }
}
