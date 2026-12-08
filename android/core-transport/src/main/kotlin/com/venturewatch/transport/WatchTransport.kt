package com.venturewatch.transport

import com.venturewatch.protocol.WatchMessage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Which watch to connect to. */
sealed interface WatchTarget {
    /** A BLE device address (T10). */
    data class Ble(val address: String, val name: String? = null) : WatchTarget

    /** The in-process simulated watch. */
    data object Virtual : WatchTarget
}

sealed interface SendResult {
    /** Acked with ok:true, or written (for messages that are not acked). */
    data object Ok : SendResult

    /** Acked with ok:false. */
    data class Rejected(val err: String?) : SendResult

    /** No ack after every retry (docs/protocol.md §5). */
    data object TimedOut : SendResult

    data object NotConnected : SendResult
}

/**
 * A link to one watch. Implementations: [FakeWatchTransport] (T9) and the BLE transport (T10).
 * Both run the same [MessageChannel], so acks, retries and duplicate handling behave the same.
 */
interface WatchTransport {
    val state: StateFlow<WatchLinkState>

    /** Messages from the watch that need an answer through [respond] (e.g. `cmd`). Hello and ping are handled here. */
    val incoming: Flow<WatchMessage>

    /** Sends [msg] with a fresh id (the id in [msg] is ignored), retrying until acked. */
    suspend fun send(msg: WatchMessage): SendResult

    /** Acks a message received from [incoming]. */
    suspend fun respond(to: WatchMessage, ok: Boolean, err: String? = null)

    /** Connects and runs the hello handshake; returns when connected or failed (see [state]). */
    suspend fun connect(target: WatchTarget)

    suspend fun disconnect()
}
