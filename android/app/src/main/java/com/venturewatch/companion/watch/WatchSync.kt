package com.venturewatch.companion.watch

import android.util.Log
import com.venturewatch.companion.bridge.BridgeStatus
import com.venturewatch.companion.bridge.LastCommand
import com.venturewatch.companion.bridge.LastNotification
import com.venturewatch.companion.data.FavoritesRepository
import com.venturewatch.companion.ha.LightsRepository
import com.venturewatch.ha.EntityState
import com.venturewatch.protocol.Ack
import com.venturewatch.protocol.Command
import com.venturewatch.protocol.Entities
import com.venturewatch.protocol.EntityInfo
import com.venturewatch.protocol.Notify
import com.venturewatch.protocol.StateUpdate
import com.venturewatch.protocol.Time
import com.venturewatch.transport.SendResult
import com.venturewatch.transport.WatchLinkState
import java.util.TimeZone
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Keeps the watch in step with the phone (docs/protocol.md §6): on every connect it sends
 * time, the favorites list and their states; after that, list changes and HA state changes.
 * T12 adds the notification queue and T13 the command handling.
 */
class WatchSync(
    private val scope: CoroutineScope,
    private val watch: WatchManager,
    private val favorites: Flow<List<String>>,
    private val lights: Flow<Map<String, EntityState>>,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val tzOffsetMin: (Long) -> Int = { TimeZone.getDefault().getOffset(it) / 60_000 },
    private val status: BridgeStatus? = null,
    /** Called after each connect, once time, favorites and states are sent (§6 steps 5-7). */
    private val onReady: suspend () -> Unit = {}
) {
    fun start() {
        scope.launch {
            // Commands are handled in T13; until then answer "busy" so the watch is not left waiting.
            watch.incoming.collect { msg ->
                Log.i(
                    TAG,
                    "from watch: ${msg::class.simpleName} ${(msg as? Command)?.let {
                        "${it.op} ${it.eid}"
                    } ?: ""}"
                )
                watch.respond(msg, ok = false, err = Ack.ERR_BUSY)
                if (msg is Command) {
                    val name = lights.first()[msg.eid]?.displayName ?: msg.eid
                    status?.commandHandled(
                        LastCommand(name, msg.op.name, ok = false, error = Ack.ERR_BUSY, atMs = clockMs())
                    )
                }
            }
        }
        scope.launch {
            watch.state.map { it is WatchLinkState.Connected }.distinctUntilChanged().collectLatest { connected ->
                if (connected) syncWhileConnected()
            }
        }
    }

    /** Runs until the link drops; collectLatest cancels it, time loop included. */
    private suspend fun syncWhileConnected() = coroutineScope {
        sendTime()
        launch {
            while (true) {
                delay(TIME_RESEND_MS)
                sendTime()
            }
        }
        var sentEntities: List<EntityInfo>? = null
        val sentStates = mutableMapOf<String, StateUpdate>()
        var readySignalled = false
        combine(favorites, lights) { f, l -> f to l }.collect { (favIds, all) ->
            val items = favIds.map { id -> entityInfo(id, all[id]) }
            if (items != sentEntities) {
                watch.send(Entities(0, items))
                sentEntities = items
                sentStates.clear()
            }
            for (id in favIds) {
                val update = stateOf(id, all[id] ?: continue)
                if (sentStates[id] != update) {
                    watch.send(update)
                    sentStates[id] = update
                }
            }
            if (!readySignalled) {
                readySignalled = true
                launch { onReady() } // §6 step 8: queued notifications (T12)
            }
        }
    }

    private suspend fun sendTime() {
        val now = clockMs()
        watch.send(Time(0, epoch = now / 1000, tzOffsetMin = tzOffsetMin(now)))
    }

    /** Debug: a notification long enough to need several frames at any MTU. */
    suspend fun sendTestNotification(): SendResult {
        val notify = Notify(
            0,
            title = "Test from the phone",
            body = "This is a test notification from Venture Watch. It is long on purpose, so it has to be " +
                "split into several BLE frames and put back together on the watch.",
            prio = Notify.PRIO_NORMAL,
            tag = "test",
            ts = clockMs() / 1000
        )
        return watch.send(notify).also { result ->
            if (result == SendResult.Ok) status?.notificationForwarded(LastNotification(notify.title, clockMs()))
        }
    }

    companion object {
        private const val TAG = "VentureWatchSync"
        const val TIME_RESEND_MS = 6 * 60 * 60 * 1000L

        fun entityInfo(id: String, state: EntityState?) = EntityInfo(
            eid = id,
            name = state?.displayName ?: id.substringAfter('.'),
            dim = state?.isDimmable == true
        )

        fun stateOf(id: String, e: EntityState): StateUpdate {
            val on = e.isOn
            return StateUpdate(0, id, on, bri = if (on && e.isDimmable) LightsRepository.percentOf(e) else null)
        }
    }
}
