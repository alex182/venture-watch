package com.venturewatch.companion.watch

import android.util.Log
import com.venturewatch.companion.bridge.BridgeStatus
import com.venturewatch.companion.bridge.LastCommand
import com.venturewatch.companion.bridge.LastNotification
import com.venturewatch.companion.data.FavoritesRepository
import com.venturewatch.companion.diag.LogCategory
import com.venturewatch.companion.diag.Summaries
import com.venturewatch.companion.ha.LightsRepository
import com.venturewatch.ha.EntityState
import com.venturewatch.protocol.Ack
import com.venturewatch.protocol.Command
import com.venturewatch.protocol.Entities
import com.venturewatch.protocol.EntityInfo
import com.venturewatch.protocol.Notify
import com.venturewatch.protocol.StateUpdate
import com.venturewatch.protocol.Time
import com.venturewatch.protocol.WatchSettings
import com.venturewatch.protocol.Weather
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
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Keeps the watch in step with the phone (docs/protocol.md §6): on every connect it sends
 * time, the favorites list and their states; after that, list changes and HA state changes.
 * After the sync it runs [onReady] (T12 notification queue). Commands from the watch go to
 * [WatchCommandHandler] (T13); their results come back as `state` through the same sync.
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
    private val onReady: suspend () -> Unit = {},
    lightControl: LightControl? = null,
    haConnected: () -> Boolean = { false },
    allowUnlock: suspend () -> Boolean = { true },
    /** Settings → Watch screen lock: (double-press wake seconds, auto-lock seconds or 0). */
    private val screenSettings: Flow<Pair<Int, Int>> = flowOf(10 to 10),
    /** Names the user set for the watch (Lights tab), by entity id. */
    private val watchNames: Flow<Map<String, String>> = flowOf(emptyMap()),
    /** Weather for the clock screen; sent only to watches with the `weather` cap. */
    private val weather: Flow<Weather?> = flowOf(null),
    private val log: (LogCategory, String) -> Unit = { _, text -> Log.i(TAG, text) }
) {
    private val commands = WatchCommandHandler(
        scope,
        lights = lightControl ?: NoLights,
        isFavorite = { it in favorites.first() },
        haConnected = { lightControl != null && haConnected() },
        respond = { cmd, ok, err -> watch.respond(cmd, ok, err) },
        stateOf = { lights.first()[it] },
        allowUnlock = allowUnlock,
        onResult = { cmd, ok, err ->
            val name = lights.first()[cmd.eid]?.displayName ?: cmd.eid
            if (ok) {
                log(LogCategory.Command, "${Summaries.message(cmd)} ($name): done")
            } else {
                log(LogCategory.Error, "${Summaries.message(cmd)} ($name) failed: $err")
            }
            status?.commandHandled(LastCommand(name, cmd.op.name, ok, err, clockMs()))
        }
    )

    fun start() {
        scope.launch {
            watch.incoming.collect { msg ->
                if (msg is Command) {
                    log(LogCategory.Command, "from watch: ${Summaries.message(msg)}")
                    commands.handle(msg)
                } else {
                    log(LogCategory.Error, "from watch, not expected: ${Summaries.message(msg)}")
                    watch.respond(msg, ok = false, err = Ack.ERR_UNKNOWN_TYPE)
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
        val caps = (watch.state.value as? WatchLinkState.Connected)?.info?.caps.orEmpty()
        if (WatchSettings.CAP in caps) {
            launch {
                screenSettings.distinctUntilChanged().collect { (wake, lock) ->
                    watch.send(WatchSettings(0, wakeS = wake, lockS = lock))
                }
            }
        }
        if (Weather.CAP in caps) {
            launch {
                var sentAny = false
                weather.distinctUntilChanged().collect { w ->
                    if (w == null && !sentAny) return@collect // nothing to clear
                    watch.send(w ?: Weather(0, cond = ""))
                    sentAny = w != null
                }
            }
        }
        var sentEntities: List<EntityInfo>? = null
        val sentStates = mutableMapOf<String, StateUpdate>()
        var readySignalled = false
        combine(favorites, lights, watchNames) { f, l, n -> Triple(f, l, n) }.collect { (favIds, all, names) ->
            val items = favIds.map { id -> entityInfo(id, all[id], names[id]) }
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

    private object NoLights : LightControl {
        override suspend fun toggle(entityId: String) = Unit
        override suspend fun turnOn(entityId: String) = Unit
        override suspend fun turnOff(entityId: String) = Unit
        override suspend fun setBrightnessPercent(entityId: String, percent: Int) = Unit
        override suspend fun lock(entityId: String) = Unit
        override suspend fun unlock(entityId: String) = Unit
        override suspend fun setColor(entityId: String, color: String) = Unit
    }

    companion object {
        private const val TAG = "VentureWatchSync"
        const val TIME_RESEND_MS = 6 * 60 * 60 * 1000L

        /** [alias] is the user's name for the watch; otherwise HA's friendly name. */
        fun entityInfo(id: String, state: EntityState?, alias: String? = null): EntityInfo {
            val kind = when (LightsRepository.domainOf(id)) {
                "lock" -> EntityInfo.KIND_LOCK
                "switch" -> EntityInfo.KIND_SWITCH
                else -> EntityInfo.KIND_LIGHT
            }
            return EntityInfo(
                eid = id,
                name = alias ?: state?.displayName ?: id.substringAfter('.'),
                kind = kind,
                dim = kind == EntityInfo.KIND_LIGHT && state?.isDimmable == true,
                ct = (kind == EntityInfo.KIND_LIGHT && state?.supportsColorTemp == true).takeIf { it },
                rgb = (kind == EntityInfo.KIND_LIGHT && state?.supportsRgb == true).takeIf { it }
            )
        }

        fun stateOf(id: String, e: EntityState): StateUpdate {
            if (e.isLock) {
                val st = if (e.isAvailable) e.state else StateUpdate.LOCK_UNAVAILABLE
                return StateUpdate(0, id, on = e.isLocked, st = st)
            }
            val on = e.isOn
            return StateUpdate(0, id, on, bri = if (on && e.isDimmable) LightsRepository.percentOf(e) else null)
        }
    }
}
