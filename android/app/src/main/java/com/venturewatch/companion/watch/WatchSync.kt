package com.venturewatch.companion.watch

import android.util.Log
import com.venturewatch.companion.bridge.BridgeStatus
import com.venturewatch.companion.bridge.LastCommand
import com.venturewatch.companion.bridge.LastNotification
import com.venturewatch.companion.brightness.BrightnessSetting
import com.venturewatch.companion.brightness.WatchBrightnessMath
import com.venturewatch.companion.camera.CameraSnapshots
import com.venturewatch.companion.data.FavoritesRepository
import com.venturewatch.companion.diag.LogCategory
import com.venturewatch.companion.diag.Summaries
import com.venturewatch.companion.findphone.PhoneFinder
import com.venturewatch.companion.ha.LightsRepository
import com.venturewatch.companion.media.PhoneMedia
import com.venturewatch.companion.steps.StepsStore
import com.venturewatch.companion.tv.TvMapping
import com.venturewatch.ha.EntityState
import com.venturewatch.protocol.Ack
import com.venturewatch.protocol.Brightness
import com.venturewatch.protocol.CameraInfo
import com.venturewatch.protocol.Cameras
import com.venturewatch.protocol.Command
import com.venturewatch.protocol.Entities
import com.venturewatch.protocol.EntityInfo
import com.venturewatch.protocol.FindPhone
import com.venturewatch.protocol.Hourly
import com.venturewatch.protocol.Media
import com.venturewatch.protocol.MediaCommand
import com.venturewatch.protocol.MediaOp
import com.venturewatch.protocol.Notify
import com.venturewatch.protocol.PlayerCommand
import com.venturewatch.protocol.PlayerInfo
import com.venturewatch.protocol.Players
import com.venturewatch.protocol.SnapRequest
import com.venturewatch.protocol.StateUpdate
import com.venturewatch.protocol.StepsDay
import com.venturewatch.protocol.Time
import com.venturewatch.protocol.WatchSettings
import com.venturewatch.protocol.Weather
import com.venturewatch.transport.SendResult
import com.venturewatch.transport.WatchLinkState
import java.time.LocalDate
import java.util.TimeZone
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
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
    /** Hourly forecast per day of [weather]; sent only to watches with the `hourly` cap. */
    private val hourly: Flow<List<Hourly>> = flowOf(emptyList()),
    /** Cameras for the watch's Cameras app; sent only to watches with the `cameras` cap. */
    private val cameras: Flow<List<CameraInfo>> = flowOf(emptyList()),
    /** Answers the watch's picture requests; without it they are refused. */
    private val snapshots: CameraSnapshots? = null,
    /** Find my phone: the watch starts and stops it, and is told when it rings. */
    private val phoneFinder: PhoneFinder? = null,
    /** What is playing on the phone, for the watch's Music app; its buttons come back here. */
    private val media: PhoneMedia? = null,
    /** The daily step goal for the watch's Steps app (in `settings`). */
    private val stepGoal: Flow<Int?> = flowOf(null),
    /** Keeps the steps the watch sends; without it they are refused. */
    private val steps: StepsStore? = null,
    /** The TVs for the watch's TV app; sent only to watches with the `players` cap. */
    private val players: Flow<List<PlayerInfo>> = flowOf(emptyList()),
    /** Runs a TV button from the watch: null when done, else the ack's error. Without it they are refused. */
    private val playerCommand: (suspend (PlayerCommand) -> String?)? = null,
    /** Settings → Watch brightness; sent only to watches with the `brightness` cap. */
    private val brightness: Flow<BrightnessSetting>? = null,
    /** The light around the phone (lux), collected only while the brightness is automatic. */
    private val ambientLux: Flow<Float> = emptyFlow(),
    /** The user changed the brightness on the watch. */
    private val onWatchBrightness: suspend (Brightness) -> Unit = {},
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
                } else if (msg is FindPhone && phoneFinder != null) {
                    log(LogCategory.Command, "from watch: ${Summaries.message(msg)}")
                    if (msg.on) {
                        val ok = phoneFinder.start("watch")
                        watch.respond(msg, ok = ok, err = if (ok) null else Ack.ERR_FAILED)
                    } else {
                        phoneFinder.stop("watch")
                        watch.respond(msg, ok = true)
                    }
                } else if (msg is StepsDay && steps != null) {
                    val date = runCatching { LocalDate.parse(msg.date) }.getOrNull()
                    if (date == null) {
                        watch.respond(msg, ok = false, err = Ack.ERR_BAD_FIELD)
                    } else {
                        steps.put(date, msg.hours)
                        watch.respond(msg, ok = true)
                    }
                } else if (msg is MediaCommand && media != null) {
                    log(LogCategory.Command, "from watch: ${Summaries.message(msg)}")
                    val ok = media.command(msg.op, msg.qid)
                    watch.respond(msg, ok = ok, err = if (ok) null else Ack.ERR_FAILED)
                    if (ok && msg.op == MediaOp.Queue) {
                        scope.launch {
                            val q = media.queue()
                            log(LogCategory.Watch, "queue for the watch: ${q.items.size} songs")
                            watch.send(q)
                        }
                    }
                } else if (msg is PlayerCommand && playerCommand != null) {
                    log(LogCategory.Command, "from watch: ${Summaries.message(msg)}")
                    // Home Assistant may take a few seconds (a TV turning on): don't hold up other messages.
                    scope.launch {
                        val err = playerCommand.invoke(msg)
                        if (err != null) log(LogCategory.Error, "${Summaries.message(msg)} failed: $err")
                        watch.respond(msg, ok = err == null, err = err)
                    }
                } else if (msg is Brightness && brightness != null) {
                    log(LogCategory.Command, "from watch: ${Summaries.message(msg)}")
                    onWatchBrightness(msg)
                    watch.respond(msg, ok = true)
                } else if (msg is SnapRequest && snapshots != null) {
                    log(LogCategory.Command, "from watch: ${Summaries.message(msg)}")
                    snapshots.handle(msg)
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
    @OptIn(ExperimentalCoroutinesApi::class)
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
                combine(screenSettings, stepGoal) { s, g -> s to g }.distinctUntilChanged().collect { (s, goal) ->
                    watch.send(WatchSettings(0, wakeS = s.first, lockS = s.second, stepGoal = goal))
                }
            }
        }
        if (Weather.CAP in caps) {
            val withHours = Hourly.CAP in caps
            launch {
                var sentAny = false
                var sentWeather: Weather? = null
                val sentHours = mutableMapOf<Int, Hourly>()
                combine(weather, if (withHours) hourly else flowOf(emptyList())) { w, h -> w to h }
                    .distinctUntilChanged()
                    .collect { (w, hours) ->
                        if (w != sentWeather && (w != null || sentAny)) {
                            watch.send(w ?: Weather(0, cond = ""))
                            sentAny = w != null
                            sentWeather = w
                            // The watch drops hours for days it no longer has.
                            val dayCount = w?.days?.size ?: 0
                            sentHours.keys.removeAll { it >= dayCount }
                        }
                        val dayCount = sentWeather?.days?.size ?: 0
                        for (h in hours) {
                            if (h.day >= dayCount || sentHours[h.day] == h) continue
                            watch.send(h)
                            sentHours[h.day] = h
                        }
                    }
            }
        }
        if (FindPhone.CAP in caps && phoneFinder != null) {
            launch {
                phoneFinder.ringing.collect { watch.send(FindPhone(0, it)) }
            }
        }
        if (Media.CAP in caps && media != null) {
            launch {
                // A StateFlow: changes made while a send waits for its ack become one fresh message.
                media.changes.collect { watch.send(media.now()) }
            }
        }
        if (Brightness.CAP in caps && brightness != null) {
            launch {
                var level: Int? = null
                brightness.flatMapLatest { s ->
                    if (!s.auto) {
                        flowOf(WatchBrightnessMath.message(s, null))
                    } else {
                        // The light sensor runs only while the brightness is automatic.
                        merge(flowOf(null), ambientLux).map { lux ->
                            if (lux !=
                                null
                            ) {
                                level = WatchBrightnessMath.follow(level, WatchBrightnessMath.levelFor(lux))
                            }
                            WatchBrightnessMath.message(s, level)
                        }
                    }
                }.distinctUntilChanged().collect { watch.send(it) }
            }
        }
        if (Players.CAP in caps) {
            launch {
                var sent: List<PlayerInfo>? = null
                var sentAt = 0L
                players.collect { list ->
                    val now = clockMs()
                    // Positions move on by themselves on the watch: only a jump is news.
                    if (TvMapping.sameShown(sent, sentAt, list, now)) return@collect
                    if (watch.send(Players(0, list)) == SendResult.Ok) {
                        sent = list
                        sentAt = now
                    }
                }
            }
        }
        if (Cameras.CAP in caps) {
            launch {
                cameras.distinctUntilChanged().collect { watch.send(Cameras(0, it)) }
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
