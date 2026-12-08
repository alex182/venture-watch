package com.venturewatch.transport.fake

import com.venturewatch.transport.FrameLink
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

enum class Direction { PhoneToWatch, WatchToPhone }

/** Faults injected into the fake link, for tests and the debug Virtual Watch. */
class LinkFaults(
    /** Delay per frame; frames are delivered in order, one after another. */
    val frameDelayMs: Long = 0,
    /** Return true to drop this frame. */
    val drop: (Direction, ByteArray) -> Boolean = { _, _ -> false }
) {
    companion object {
        val None = LinkFaults()

        fun randomDrops(probability: Double, frameDelayMs: Long = 0, random: Random = Random.Default) =
            LinkFaults(frameDelayMs) { _, _ -> random.nextDouble() < probability }
    }
}

/** Two connected [FrameLink]s, like a BLE connection, with injectable drops and delays. */
class FramePipe(scope: CoroutineScope, private val faults: LinkFaults, private val linkMtu: Int) {
    private val toWatch = Channel<ByteArray>(Channel.UNLIMITED)
    private val toPhone = Channel<ByteArray>(Channel.UNLIMITED)
    private val deliveredToWatch = Channel<ByteArray>(Channel.UNLIMITED)
    private val deliveredToPhone = Channel<ByteArray>(Channel.UNLIMITED)
    private val jobs: List<Job> = listOf(
        scope.launch { forward(toWatch, deliveredToWatch) },
        scope.launch { forward(toPhone, deliveredToPhone) }
    )

    @Volatile private var open = true

    private suspend fun forward(from: Channel<ByteArray>, to: Channel<ByteArray>) {
        for (frame in from) {
            if (faults.frameDelayMs > 0) delay(faults.frameDelayMs)
            to.send(frame)
        }
    }

    private inner class End(
        private val out: Channel<ByteArray>,
        inbox: Channel<ByteArray>,
        private val dir: Direction
    ) : FrameLink {
        override val mtu: Int get() = linkMtu
        override val frames: Flow<ByteArray> = inbox.receiveAsFlow()

        override suspend fun write(frame: ByteArray) {
            check(open) { "link closed" }
            if (!faults.drop(dir, frame)) out.send(frame)
        }
    }

    val phone: FrameLink = End(toWatch, deliveredToPhone, Direction.PhoneToWatch)
    val watch: FrameLink = End(toPhone, deliveredToWatch, Direction.WatchToPhone)

    fun close() {
        open = false
        jobs.forEach { it.cancel() }
        listOf(toWatch, toPhone, deliveredToWatch, deliveredToPhone).forEach { it.close() }
    }
}
