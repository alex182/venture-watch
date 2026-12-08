package com.venturewatch.transport

import com.venturewatch.protocol.Ack
import com.venturewatch.protocol.DecodeResult
import com.venturewatch.protocol.FrameDecoder
import com.venturewatch.protocol.FrameEncoder
import com.venturewatch.protocol.FrameResult
import com.venturewatch.protocol.MessageCodec
import com.venturewatch.protocol.MessageIds
import com.venturewatch.protocol.Ping
import com.venturewatch.protocol.Pong
import com.venturewatch.protocol.WatchMessage
import com.venturewatch.protocol.withId
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** One connection's frame pipe: BLE writes/notifications, or the in-memory pipe of the fake. */
interface FrameLink {
    /** Current ATT MTU; read before each message is framed. */
    val mtu: Int

    /** Frames from the other side, in arrival order. */
    val frames: Flow<ByteArray>

    /** Sends one frame. Throws if the link is gone. */
    suspend fun write(frame: ByteArray)
}

/** Something worth showing in the diagnostics log (T14). */
sealed interface LinkEvent {
    data class FrameRejected(val reason: FrameResult.Reason) : LinkEvent

    data class BadMessage(val error: DecodeResult.Error) : LinkEvent

    data class Retry(val id: Int, val attempt: Int) : LinkEvent

    data class Duplicate(val id: Int) : LinkEvent
}

/**
 * Messages over a [FrameLink] with the reliability rules of docs/protocol.md §5:
 * ids, ack timeout and retries with the same id, duplicate suppression, and ping/pong.
 * Used on both ends: the phone, and the simulated watch.
 */
class MessageChannel(
    private val link: FrameLink,
    scope: CoroutineScope,
    private val ackTimeoutMs: Long = ACK_TIMEOUT_MS,
    private val retries: Int = RETRIES,
    private val ids: MessageIds = MessageIds(),
    private val onEvent: (LinkEvent) -> Unit = {}
) {
    private val writeLock = Mutex()
    private val awaitingAck = ConcurrentHashMap<Int, CompletableDeferred<Ack>>()
    private val awaitingPong = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()

    /** Ids received recently -> the ack we sent (null until [respond] is called). */
    private val seen = object : LinkedHashMap<Int, Ack?>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Ack?>) = size > DEDUP_IDS
    }
    private val seenLock = Any()

    private val _incoming = Channel<WatchMessage>(Channel.UNLIMITED)

    /**
     * Messages that need an answer through [respond]. Acks, pings and pongs are handled here.
     * Buffered until collected, so nothing is lost before the collector starts; one collector only.
     */
    val incoming: Flow<WatchMessage> = _incoming.receiveAsFlow()

    private val reader: Job = scope.launch {
        val decoder = FrameDecoder()
        link.frames.collect { frame ->
            when (val r = decoder.accept(frame)) {
                is FrameResult.Complete -> handle(MessageCodec.decode(r.message))
                is FrameResult.Rejected -> onEvent(LinkEvent.FrameRejected(r.reason))
                FrameResult.Incomplete -> Unit
            }
        }
    }

    private suspend fun handle(result: DecodeResult) {
        val msg = when (result) {
            is DecodeResult.Ok -> result.message

            is DecodeResult.Error -> {
                onEvent(LinkEvent.BadMessage(result))
                result.id?.let { writeMessage(Ack(ids.next(), it, ok = false, err = result.err)) }
                return
            }
        }
        when (msg) {
            is Ack -> awaitingAck[msg.ack]?.complete(msg)

            is Pong -> awaitingPong[msg.id]?.complete(Unit)

            is Ping -> writeMessage(Pong(msg.id))

            else -> {
                val (isNew, previous) = synchronized(seenLock) {
                    if (seen.containsKey(msg.id)) {
                        false to seen[msg.id]
                    } else {
                        seen[msg.id] = null
                        true to null
                    }
                }
                if (isNew) {
                    _incoming.send(msg)
                } else {
                    onEvent(LinkEvent.Duplicate(msg.id))
                    // Same answer as before; never applied twice. No answer yet: the first copy is still being handled.
                    previous?.let { writeMessage(it.copy(id = ids.next())) }
                }
            }
        }
    }

    suspend fun send(msg: WatchMessage): SendResult {
        val id = ids.next()
        val out = msg.withId(id)
        if (!out.needsAck) {
            return if (writeMessage(out)) SendResult.Ok else SendResult.NotConnected
        }
        val ack = CompletableDeferred<Ack>()
        awaitingAck[id] = ack
        try {
            repeat(1 + retries) { attempt ->
                if (attempt > 0) onEvent(LinkEvent.Retry(id, attempt))
                if (!writeMessage(out)) return SendResult.NotConnected
                val answer = withTimeoutOrNull(ackTimeoutMs) { ack.await() }
                if (answer != null) return if (answer.ok) SendResult.Ok else SendResult.Rejected(answer.err)
            }
            return SendResult.TimedOut
        } finally {
            awaitingAck.remove(id)
        }
    }

    suspend fun respond(to: WatchMessage, ok: Boolean, err: String? = null) {
        val ack = Ack(ids.next(), ack = to.id, ok = ok, err = if (ok) null else err)
        synchronized(seenLock) { seen[to.id] = ack }
        writeMessage(ack)
    }

    /** True if a pong came back within the ack timeout. */
    suspend fun ping(): Boolean {
        val id = ids.next()
        val pong = CompletableDeferred<Unit>()
        awaitingPong[id] = pong
        try {
            if (!writeMessage(Ping(id))) return false
            return withTimeoutOrNull(ackTimeoutMs) { pong.await() } != null
        } finally {
            awaitingPong.remove(id)
        }
    }

    fun close() {
        reader.cancel()
        _incoming.close()
    }

    /** All frames of one message, never interleaved with another. False if the link is gone. */
    private suspend fun writeMessage(msg: WatchMessage): Boolean = try {
        writeLock.withLock {
            FrameEncoder.encode(msg, link.mtu).forEach { link.write(it) }
        }
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    companion object {
        const val ACK_TIMEOUT_MS = 2_000L
        const val RETRIES = 3
        const val DEDUP_IDS = 16
    }
}
