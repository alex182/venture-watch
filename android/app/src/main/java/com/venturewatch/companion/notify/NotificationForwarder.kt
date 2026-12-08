package com.venturewatch.companion.notify

import com.venturewatch.ha.HaEvent
import com.venturewatch.protocol.Ack
import com.venturewatch.protocol.Notify
import com.venturewatch.protocol.NotifyClear
import com.venturewatch.protocol.WatchMessage
import com.venturewatch.transport.SendResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * HA → watch notifications (T12). Every `venture_watch_notify` event goes into a
 * [NotifyQueue], which is sent in order while the watch is ready. A notification the
 * watch doesn't confirm stays queued for the next connection (docs/protocol.md §5, §6).
 *
 * "Ready" means connected *and* the connect sequence (time, favorites, states) is done:
 * [WatchSync][com.venturewatch.companion.watch.WatchSync] calls [onWatchReady] then, and
 * [linkUp] going false clears it.
 */
class NotificationForwarder(
    private val scope: CoroutineScope,
    private val events: Flow<HaEvent>,
    private val send: suspend (WatchMessage) -> SendResult,
    private val linkUp: Flow<Boolean>,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val store: NotifyStore? = null,
    private val onForwarded: (Notify) -> Unit = {},
    private val phone: PhoneNotifications? = null,
    private val log: (String) -> Unit = {},
    private val logError: (String) -> Unit = log
) {
    private val mutex = Mutex()
    private val queue = NotifyQueue(clockMs = clockMs)

    @Volatile
    private var ready = false

    fun start() {
        scope.launch {
            store?.let { s ->
                val saved = s.loadQueue()
                mutex.withLock { queue.restore(saved) }
                if (saved.isNotEmpty()) log("restored ${queue.size} queued notifications")
                launch { s.ttlMinutes.collect { m -> mutex.withLock { queue.ttlMs = m * 60_000L } } }
            }
            launch { linkUp.collect { up -> if (!up) ready = false } }
            events.collect { event ->
                // One bad event must not stop the forwarder for good.
                try {
                    handle(event)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logError("could not handle a notification event: ${e::class.simpleName}: ${e.message}")
                }
            }
        }
    }

    /** The watch is connected and synced: send what is queued. */
    suspend fun onWatchReady() {
        ready = true
        flush()
    }

    suspend fun queuedCount(): Int = mutex.withLock {
        queue.expire()
        queue.size
    }

    private suspend fun handle(event: HaEvent) {
        when (val r = NotifyMapping.fromEvent(event.data, event.timeFired, clockMs())) {
            is HaNotifyRequest.Invalid -> log("ignored ${NotifyMapping.EVENT_TYPE}: ${r.reason}")

            is HaNotifyRequest.Clear -> {
                log("from HA: clear tag ${r.tag}")
                phone?.cancel(r.tag)
                mutex.withLock {
                    queue.clear(r.tag)
                    persist()
                }
                if (ready) send(NotifyClear(0, r.tag))
            }

            is HaNotifyRequest.Show -> {
                log("from HA: \"${r.notify.title.take(40)}\" prio ${r.notify.prio}, tag ${r.notify.tag ?: "none"}")
                phone?.show(r.notify)
                val waiting = mutex.withLock {
                    queue.add(r.notify)
                    persist()
                    queue.size
                }
                if (!ready) log("watch not connected: kept in the queue ($waiting waiting)")
                flush()
            }
        }
    }

    private suspend fun flush() = mutex.withLock {
        var changed = queue.expire() > 0
        while (ready) {
            val next = queue.peek() ?: break
            val msg = next.toMessage()
            when (val result = send(msg)) {
                SendResult.Ok -> {
                    log("delivered to the watch: \"${msg.title.take(40)}\" after ${clockMs() - next.queuedAtMs} ms")
                    queue.remove(next)
                    changed = true
                    onForwarded(msg)
                }

                is SendResult.Rejected if result.err == Ack.ERR_BUSY -> {
                    log("watch busy, kept for later")
                    break
                }

                is SendResult.Rejected -> {
                    // The watch refused it (e.g. bad_field): sending again won't help.
                    logError("watch rejected a notification: $result")
                    queue.remove(next)
                    changed = true
                }

                else -> {
                    // TimedOut after every retry, or the link dropped: §5 says keep it for
                    // the next connection, so don't try again until onWatchReady.
                    log("not delivered ($result), kept for the next connection")
                    ready = false
                    break
                }
            }
        }
        if (changed) persist()
    }

    private suspend fun persist() {
        // Losing the saved copy only matters after an app restart: never crash for it.
        try {
            store?.saveQueue(queue.snapshot())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logError("could not save the queue: ${e::class.simpleName}: ${e.message}")
        }
    }
}
