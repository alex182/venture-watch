package com.venturewatch.protocol

/**
 * Splits messages into frames that fit one ATT write or notification, and joins them
 * back (docs/protocol.md §3). Each frame is a 1-byte header then payload bytes:
 *
 *     bit 7  FIRST  first frame of a message
 *     bit 6  LAST   last frame of a message
 *     bits 0-5 seq  0 on the FIRST frame, +1 per frame, wrapping 63 -> 0
 */
object Frame {
    const val FIRST = 0x80
    const val LAST = 0x40
    const val SEQ_MASK = 0x3F
    const val HEADER_BYTES = 1

    /** Payload bytes per frame at this ATT MTU. */
    fun payloadSize(mtu: Int): Int {
        require(mtu >= WatchGatt.DEFAULT_MTU) { "MTU below the BLE minimum of 23" }
        return mtu - WatchGatt.ATT_OVERHEAD - HEADER_BYTES
    }
}

object FrameEncoder {
    fun encode(message: ByteArray, mtu: Int): List<ByteArray> {
        require(message.isNotEmpty()) { "empty message" }
        require(message.size <= Limits.MESSAGE_MAX_BYTES) { "message too large" }
        val size = Frame.payloadSize(mtu)
        val count = (message.size + size - 1) / size
        return List(count) { i ->
            val start = i * size
            val end = minOf(start + size, message.size)
            var header = i and Frame.SEQ_MASK
            if (i == 0) header = header or Frame.FIRST
            if (i == count - 1) header = header or Frame.LAST
            byteArrayOf(header.toByte()) + message.copyOfRange(start, end)
        }
    }

    /** JSON-encodes [msg] and frames it. */
    fun encode(msg: WatchMessage, mtu: Int): List<ByteArray> = encode(MessageCodec.encode(msg), mtu)
}

sealed interface FrameResult {
    /** Frame accepted; the message needs more frames. */
    data object Incomplete : FrameResult

    data class Complete(val message: ByteArray) : FrameResult {
        override fun equals(other: Any?) = other is Complete && message.contentEquals(other.message)

        override fun hashCode() = message.contentHashCode()
    }

    /** Frame rejected. Any partly received message was thrown away too. */
    data class Rejected(val reason: Reason) : FrameResult

    enum class Reason { EmptyFrame, NoFirstFrame, OutOfOrder, TooLarge }
}

/** Reassembles frames from one direction of one connection. Not thread-safe. */
class FrameDecoder(private val maxBytes: Int = Limits.MESSAGE_MAX_BYTES) {
    private var buffer: java.io.ByteArrayOutputStream? = null
    private var expectedSeq = 0

    /** Partly received messages dropped because a new FIRST frame arrived. */
    var interrupted = 0
        private set

    fun reset() {
        buffer = null
    }

    fun accept(frame: ByteArray): FrameResult {
        if (frame.isEmpty()) return reject(FrameResult.Reason.EmptyFrame)
        val header = frame[0].toInt() and 0xFF
        val seq = header and Frame.SEQ_MASK
        if (header and Frame.FIRST != 0) {
            if (buffer != null) interrupted++
            if (seq != 0) return reject(FrameResult.Reason.OutOfOrder)
            buffer = java.io.ByteArrayOutputStream()
        } else {
            if (buffer == null) return reject(FrameResult.Reason.NoFirstFrame)
            if (seq != expectedSeq) return reject(FrameResult.Reason.OutOfOrder)
        }
        val buf = buffer!!
        if (buf.size() + frame.size - 1 > maxBytes) return reject(FrameResult.Reason.TooLarge)
        buf.write(frame, 1, frame.size - 1)
        expectedSeq = (seq + 1) and Frame.SEQ_MASK
        if (header and Frame.LAST != 0) {
            buffer = null
            return FrameResult.Complete(buf.toByteArray())
        }
        return FrameResult.Incomplete
    }

    private fun reject(reason: FrameResult.Reason): FrameResult {
        buffer = null
        return FrameResult.Rejected(reason)
    }
}
