package com.venturewatch.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FramingTest {
    private val big = Notify(
        id = 42,
        title = "Washing machine",
        body = "The washing machine has finished. ".repeat(5),
        prio = Notify.PRIO_NORMAL,
        tag = "laundry",
        ts = 1_765_200_000
    )

    private fun reassemble(frames: List<ByteArray>, decoder: FrameDecoder = FrameDecoder()): ByteArray {
        frames.dropLast(1).forEach { assertEquals(FrameResult.Incomplete, decoder.accept(it)) }
        return (decoder.accept(frames.last()) as FrameResult.Complete).message
    }

    private fun roundTrip(mtu: Int): List<ByteArray> {
        val frames = FrameEncoder.encode(big, mtu)
        frames.forEach { assertTrue("frame fits the MTU", it.size <= mtu - WatchGatt.ATT_OVERHEAD) }
        assertEquals(DecodeResult.Ok(Limits.normalize(big)), MessageCodec.decode(reassemble(frames)))
        return frames
    }

    @Test
    fun chunksAtDefaultMtu23() {
        val frames = roundTrip(23)
        val json = MessageCodec.encode(big)
        assertEquals((json.size + 18) / 19, frames.size)
        assertEquals(0x80, frames.first()[0].toInt() and 0xFF)
        assertEquals(0x40 or (frames.size - 1), frames.last()[0].toInt() and 0xFF)
    }

    @Test
    fun chunksAtMtu247() {
        val frames = roundTrip(247)
        assertEquals(2, frames.size)
        assertEquals(243, frames[0].size - 1)
    }

    @Test
    fun smallMessageIsOneFrameWithFirstAndLast() {
        val frames = FrameEncoder.encode(Ping(1), 23)
        assertEquals(1, frames.size)
        assertEquals(0xC0, frames[0][0].toInt() and 0xFF)
    }

    @Test
    fun sequenceWrapsPast63() {
        val msg = ByteArray(Limits.MESSAGE_MAX_BYTES) { 'a'.code.toByte() }
        val frames = FrameEncoder.encode(msg, 23)
        assertTrue(frames.size > 64)
        assertEquals(0, frames[64][0].toInt() and Frame.SEQ_MASK)
        assertArrayEquals(msg, reassemble(frames))
    }

    @Test
    fun missingChunkIsRejected() {
        val frames = FrameEncoder.encode(big, 23)
        val d = FrameDecoder()
        d.accept(frames[0])
        d.accept(frames[1])
        assertEquals(FrameResult.Rejected(FrameResult.Reason.OutOfOrder), d.accept(frames[3]))
        // The rest of that message is refused too, until a new FIRST frame.
        assertEquals(FrameResult.Rejected(FrameResult.Reason.NoFirstFrame), d.accept(frames[4]))
        // The sender's retry then goes through.
        assertEquals(DecodeResult.Ok(Limits.normalize(big)), MessageCodec.decode(reassemble(frames, d)))
    }

    @Test
    fun outOfOrderChunksAreRejected() {
        val frames = FrameEncoder.encode(big, 23)
        val d = FrameDecoder()
        d.accept(frames[0])
        assertEquals(FrameResult.Rejected(FrameResult.Reason.OutOfOrder), d.accept(frames[2]))
        assertEquals(FrameResult.Rejected(FrameResult.Reason.NoFirstFrame), d.accept(frames[1]))
    }

    @Test
    fun missingLastChunkIsDroppedWhenTheNextMessageStarts() {
        val first = FrameEncoder.encode(big, 23)
        val d = FrameDecoder()
        first.dropLast(1).forEach { d.accept(it) }
        val ping = FrameEncoder.encode(Ping(9), 23)
        assertEquals(DecodeResult.Ok(Ping(9)), MessageCodec.decode((d.accept(ping[0]) as FrameResult.Complete).message))
        assertEquals(1, d.interrupted)
    }

    @Test
    fun emptyOversizedAndBadFirstFramesAreRejected() {
        val d = FrameDecoder(maxBytes = 30)
        assertEquals(FrameResult.Rejected(FrameResult.Reason.EmptyFrame), d.accept(ByteArray(0)))
        assertEquals(FrameResult.Rejected(FrameResult.Reason.OutOfOrder), d.accept(byteArrayOf(0x85.toByte(), 1)))
        val frames = FrameEncoder.encode(ByteArray(40) { 1 }, 23)
        d.accept(frames[0])
        assertEquals(FrameResult.Rejected(FrameResult.Reason.TooLarge), d.accept(frames[1]))
    }

    /** The worked example in docs/protocol.md §7; keep the two in step. */
    @Test
    fun workedExampleFromTheSpec() {
        val msg =
            Notify(7, title = "Front door", body = "Front door opened", prio = 1, tag = "door", ts = 1_765_200_000)
        val hex = FrameEncoder.encode(msg, 23).map { f -> f.joinToString(" ") { "%02x".format(it) } }
        assertEquals(EXAMPLE_FRAMES, hex)
    }

    @Test
    fun workedExampleAckFromTheSpec() {
        val ack = MessageCodec.encode(Ack(1, ack = 7, ok = true))
        assertEquals("""{"t":"ack","id":1,"ack":7,"ok":true}""", ack.decodeToString())
        val frames = FrameEncoder.encode(ack, 23)
        assertEquals(listOf(0x80, 0x41), frames.map { it[0].toInt() and 0xFF })
        assertEquals(listOf(20, 18), frames.map { it.size })
        assertEquals(
            listOf(0xC0),
            FrameEncoder.encode(
                MessageCodec.encode(Notify(7, "Front door", "Front door opened", 1, "door", 1_765_200_000)),
                247
            ).map {
                it[0].toInt() and
                    0xFF
            }
        )
    }

    companion object {
        val EXAMPLE_FRAMES = listOf(
            "80 7b 22 74 22 3a 22 6e 6f 74 69 66 79 22 2c 22 69 64 22 3a",
            "01 37 2c 22 74 69 74 6c 65 22 3a 22 46 72 6f 6e 74 20 64 6f",
            "02 6f 72 22 2c 22 62 6f 64 79 22 3a 22 46 72 6f 6e 74 20 64",
            "03 6f 6f 72 20 6f 70 65 6e 65 64 22 2c 22 70 72 69 6f 22 3a",
            "04 31 2c 22 74 61 67 22 3a 22 64 6f 6f 72 22 2c 22 74 73 22",
            "45 3a 31 37 36 35 32 30 30 30 30 30 7d"
        )
    }
}
