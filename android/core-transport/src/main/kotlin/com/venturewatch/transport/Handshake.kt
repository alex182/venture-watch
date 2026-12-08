package com.venturewatch.transport

import com.venturewatch.protocol.Hello
import com.venturewatch.protocol.ProtocolVersion
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.withTimeoutOrNull

sealed interface HandshakeResult {
    data class Ok(val watch: Hello) : HandshakeResult

    data class Failed(val reason: String) : HandshakeResult
}

/**
 * Phone side of docs/protocol.md §6 step 4: send our hello, wait for the watch's ack
 * and its own hello (delivered into [theirHello] by whoever collects [MessageChannel.incoming]),
 * and check the protocol version.
 */
suspend fun MessageChannel.phoneHandshake(
    theirHello: Deferred<Hello>,
    phoneName: String = "Venture Phone",
    timeoutMs: Long = HANDSHAKE_TIMEOUT_MS
): HandshakeResult {
    val sent = send(Hello(0, v = ProtocolVersion.CURRENT, name = phoneName, caps = listOf("notify", "lights")))
    if (sent != SendResult.Ok) return HandshakeResult.Failed("Watch did not answer hello ($sent)")
    val hello = withTimeoutOrNull(timeoutMs) { theirHello.await() }
        ?: return HandshakeResult.Failed("Watch did not send its hello")
    return if (hello.v != ProtocolVersion.CURRENT) {
        HandshakeResult.Failed(
            "Watch uses protocol ${hello.v}, app uses ${ProtocolVersion.CURRENT}. Update the watch firmware."
        )
    } else {
        HandshakeResult.Ok(hello)
    }
}

const val HANDSHAKE_TIMEOUT_MS = 5_000L
