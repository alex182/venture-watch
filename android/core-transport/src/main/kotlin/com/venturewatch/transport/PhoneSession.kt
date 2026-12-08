package com.venturewatch.transport

import com.venturewatch.protocol.Hello
import com.venturewatch.protocol.WatchMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.launch

/**
 * The phone's end of one watch connection, whatever carries the frames: the message
 * channel, the hello handshake, and routing of everything else to [forward].
 * Shared by [com.venturewatch.transport.fake.FakeWatchTransport] and the BLE transport.
 */
class PhoneSession(
    link: FrameLink,
    scope: CoroutineScope,
    forward: SendChannel<WatchMessage>,
    ackTimeoutMs: Long = MessageChannel.ACK_TIMEOUT_MS,
    onEvent: (LinkEvent) -> Unit = {}
) {
    val channel = MessageChannel(link, scope, ackTimeoutMs = ackTimeoutMs, onEvent = onEvent)
    private val theirHello = CompletableDeferred<Hello>()

    init {
        scope.launch {
            channel.incoming.collect { msg ->
                if (msg is Hello) {
                    channel.respond(msg, ok = true)
                    theirHello.complete(msg)
                } else {
                    forward.send(msg)
                }
            }
        }
    }

    suspend fun handshake(phoneName: String = "Venture Phone"): HandshakeResult =
        channel.phoneHandshake(theirHello, phoneName)

    fun close() = channel.close()
}
