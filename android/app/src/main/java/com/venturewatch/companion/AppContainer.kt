package com.venturewatch.companion

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import com.venturewatch.companion.bridge.BridgeSettings
import com.venturewatch.companion.bridge.BridgeStatus
import com.venturewatch.companion.bridge.LastNotification
import com.venturewatch.companion.brightness.AmbientLight
import com.venturewatch.companion.brightness.WatchBrightnessSettings
import com.venturewatch.companion.camera.CameraPictures
import com.venturewatch.companion.camera.CameraRepository
import com.venturewatch.companion.camera.CameraSnapshots
import com.venturewatch.companion.data.AndroidKeystoreKey
import com.venturewatch.companion.data.EncryptedSecretStore
import com.venturewatch.companion.data.FavoritesRepository
import com.venturewatch.companion.data.LockSettings
import com.venturewatch.companion.data.SecretStore
import com.venturewatch.companion.data.SettingsRepository
import com.venturewatch.companion.data.WatchScreenSettings
import com.venturewatch.companion.data.WatchSettingsRepository
import com.venturewatch.companion.data.WeatherSettings
import com.venturewatch.companion.diag.EventLog
import com.venturewatch.companion.diag.LogCategory
import com.venturewatch.companion.diag.LogFormat
import com.venturewatch.companion.diag.Summaries
import com.venturewatch.companion.findphone.AlarmRinger
import com.venturewatch.companion.findphone.FindPhoneNotification
import com.venturewatch.companion.findphone.PhoneFinder
import com.venturewatch.companion.ha.HaConnectionManager
import com.venturewatch.companion.ha.LightsRepository
import com.venturewatch.companion.ha.connectionWanted
import com.venturewatch.companion.media.MediaBridge
import com.venturewatch.companion.notify.NotificationForwarder
import com.venturewatch.companion.notify.NotifyMapping
import com.venturewatch.companion.notify.NotifyStore
import com.venturewatch.companion.notify.PhoneNotifications
import com.venturewatch.companion.steps.StepReminders
import com.venturewatch.companion.steps.StepsSettings
import com.venturewatch.companion.steps.StepsStore
import com.venturewatch.companion.tv.TvGroup
import com.venturewatch.companion.tv.TvPlayers
import com.venturewatch.companion.tv.TvSettings
import com.venturewatch.companion.ui.settings.ApiChecker
import com.venturewatch.companion.watch.WatchManager
import com.venturewatch.companion.watch.WatchSync
import com.venturewatch.companion.weather.WeatherRepository
import com.venturewatch.ha.HaConnectionState
import com.venturewatch.ha.HaRestClient
import com.venturewatch.ha.HaWebSocketClient
import com.venturewatch.transport.LinkEvent
import com.venturewatch.transport.WatchLinkState
import com.venturewatch.transport.ble.AndroidGattFactory
import com.venturewatch.transport.ble.BleScanner
import com.venturewatch.transport.ble.BleWatchTransport
import com.venturewatch.transport.fake.FakeWatchTransport
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

private val Context.settingsStore: DataStore<Preferences> by preferencesDataStore(name = "settings")
private val Context.secretsStore: DataStore<Preferences> by preferencesDataStore(name = "secrets")

/** Manual dependency injection: one instance per process, owned by [VentureApplication]. */
class AppContainer(context: Context) {
    private val app = context.applicationContext

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    val secretStore: SecretStore = EncryptedSecretStore(app.secretsStore) { AndroidKeystoreKey.get() }

    val settingsRepository = SettingsRepository(app.settingsStore, secretStore)

    /** Diagnostics for the Log tab (T14). Lines are scrubbed of the HA token before they are kept. */
    val eventLog = EventLog(sink = { android.util.Log.i("Venture" + LogFormat.tag(it.category), it.text) })

    val haRestClient = HaRestClient(httpClient)

    val apiChecker = ApiChecker { url, token -> haRestClient.checkApi(url, token) }

    /** Lives as long as the process. Connections are kept up only while wanted (see [connectionWanted]). */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val haClient =
        HaWebSocketClient(httpClient, appScope, onError = { eventLog.log(LogCategory.Error, "Home Assistant: $it") })

    val favoritesRepository = FavoritesRepository(app.settingsStore)

    val lightsRepository = LightsRepository(haClient, appScope, onEvent = { eventLog.log(LogCategory.Ha, it) })

    /** True while an activity of the app is started (on screen). Set by MainActivity. */
    val uiVisible = MutableStateFlow(false)

    val bridgeStatus = BridgeStatus()

    val bridgeSettings = BridgeSettings(app.settingsStore)

    val lockSettings = LockSettings(app.settingsStore)

    val weatherSettings = WeatherSettings(app.settingsStore)

    val watchScreenSettings = WatchScreenSettings(app.settingsStore)

    val weatherRepository = WeatherRepository(
        appScope,
        haClient,
        weatherSettings.entityId,
        log = { eventLog.log(LogCategory.Ha, it) }
    )

    /** Find my phone (rung from the watch); stopped on the watch, in the app or from its notification. */
    val phoneFinder = PhoneFinder(
        appScope,
        AlarmRinger(app),
        FindPhoneNotification(app),
        log = { eventLog.log(LogCategory.Watch, it) }
    )

    val stepsSettings = StepsSettings(app.settingsStore)

    /** Steps from the watch, by day and hour. */
    val stepsStore = StepsStore(File(app.filesDir, "steps.json"), log = { eventLog.log(LogCategory.Error, it) })

    /** What is playing on the phone, for the watch's Music app (needs notification access). */
    val mediaBridge = MediaBridge(app, appScope, log = { eventLog.log(LogCategory.Watch, it) })

    val tvSettings = TvSettings(app.settingsStore)

    val brightnessSettings = WatchBrightnessSettings(app.settingsStore)

    /** The phone's light sensor, for the watch's automatic brightness. */
    val ambientLight = AmbientLight(app)

    /** The TV rows the watch shows now, for the picture requests. */
    private val tvGroupsNow = MutableStateFlow<List<TvGroup>>(emptyList())

    /** TVs (Home Assistant media players) for the watch's TV app. */
    val tvPlayers = TvPlayers(
        appScope,
        haClient,
        tvSettings.chosen,
        image = { path ->
            settingsRepository.token()?.let { haRestClient.image(settingsRepository.current().baseUrl, it, path) }
        },
        log = { eventLog.log(LogCategory.Ha, it) }
    )

    val cameraRepository = CameraRepository(appScope, haClient, log = { eventLog.log(LogCategory.Ha, it) })

    val haConnectionManager = HaConnectionManager(
        settingsRepository,
        haClient,
        appScope,
        wanted = connectionWanted(uiVisible, bridgeStatus.running)
    )

    val watchSettings = WatchSettingsRepository(app.settingsStore, allowVirtual = BuildConfig.DEBUG)

    /** The in-process virtual watch (debug builds; T9). */
    val virtualWatch = FakeWatchTransport(appScope)

    val bleScanner = BleScanner(app)

    val bleTransport = BleWatchTransport(
        appScope,
        AndroidGattFactory(app),
        onEvent = { e ->
            val bad = e is LinkEvent.BadMessage || e is LinkEvent.FrameRejected
            eventLog.log(if (bad) LogCategory.Error else LogCategory.Watch, "watch link: $e")
        },
        onLog = { eventLog.log(LogCategory.Watch, "bluetooth: $it") }
    )

    val watchManager = WatchManager(
        appScope,
        watchSettings,
        virtual = virtualWatch,
        bluetooth = bleTransport,
        defaultKind = watchSettings.default,
        log = eventLog::log
    )

    val notifyStore = NotifyStore(app.settingsStore)

    val phoneNotifications = PhoneNotifications(app, notifyStore.showOnPhone)

    /** HA `venture_watch_notify` events → queue → watch (T12). */
    val notificationForwarder = NotificationForwarder(
        appScope,
        events = haClient.subscribeEvents(NotifyMapping.EVENT_TYPE),
        send = { watchManager.send(it) },
        linkUp = watchManager.state.map { it is WatchLinkState.Connected },
        store = notifyStore,
        onForwarded = { bridgeStatus.notificationForwarded(LastNotification(it.title, System.currentTimeMillis())) },
        phone = phoneNotifications,
        log = { eventLog.log(LogCategory.Notify, it) },
        logError = { eventLog.log(LogCategory.Error, it) }
    )

    val watchSync = WatchSync(
        appScope,
        watchManager,
        favoritesRepository.favorites,
        lightsRepository.lights,
        status = bridgeStatus,
        onReady = { notificationForwarder.onWatchReady() },
        lightControl = lightsRepository,
        haConnected = { haClient.state.value == HaConnectionState.Connected },
        allowUnlock = { lockSettings.allowWatchUnlock.first() },
        watchNames = favoritesRepository.watchNames,
        screenSettings = combine(watchScreenSettings.wakeSeconds, watchScreenSettings.autoLockSeconds) { w, l ->
            w to l
        },
        weather = weatherRepository.report,
        hourly = weatherRepository.hourly,
        cameras = cameraRepository.cameras,
        phoneFinder = phoneFinder,
        media = mediaBridge,
        stepGoal = stepsSettings.goal,
        steps = stepsStore,
        players = tvPlayers.players,
        brightness = brightnessSettings.setting,
        ambientLux = ambientLight.lux(),
        onWatchBrightness = { b ->
            if (b.auto) brightnessSettings.setAuto(true) else brightnessSettings.setManual(b.pct)
        },
        playerCommand = { cmd -> tvPlayers.command(cmd.eid, cmd.op, tvPlayers.groups.first()) },
        snapshots = CameraSnapshots(
            appScope,
            cameras = { cameraRepository.cameras.value },
            haConnected = { haClient.state.value == HaConnectionState.Connected },
            fetch = { eid ->
                val token = settingsRepository.token()
                token?.let { haRestClient.cameraSnapshot(settingsRepository.current().baseUrl, it, eid) }
            },
            fit = CameraPictures::forWatch,
            respond = { req, ok, err -> watchManager.respond(req, ok, err) },
            send = { watchManager.send(it) },
            artwork = mediaBridge::artwork,
            isPlayer = { eid -> tvGroupsNow.value.any { it.id == eid } },
            playerArt = { eid -> tvPlayers.artwork(eid, tvGroupsNow.value) },
            log = { eventLog.log(LogCategory.Watch, it) }
        ),
        log = eventLog::log
    )

    /** At the reminder hours, the watch says how many steps are left to the goal. */
    val stepReminders = StepReminders(
        appScope,
        stepsSettings,
        stepsStore,
        linkUp = watchManager.state.map { it is WatchLinkState.Connected },
        send = { watchManager.send(it) },
        log = { eventLog.log(LogCategory.Notify, it) }
    )

    fun start() {
        // Register the token before anything can log, and again whenever it is replaced.
        appScope.launch {
            settingsRepository.settings.map { it.hasToken }.collect {
                settingsRepository.token()?.let(eventLog::addSecret)
            }
        }
        appScope.launch {
            haClient.state.collect {
                val failed = it is HaConnectionState.AuthFailed
                val where = if (it ==
                    HaConnectionState.Connecting
                ) {
                    " to ${settingsRepository.current().baseUrl}"
                } else {
                    ""
                }
                eventLog.log(if (failed) LogCategory.Error else LogCategory.Ha, Summaries.ha(it) + where)
            }
        }
        appScope.launch {
            watchManager.state.collect {
                val failed = it is WatchLinkState.Failed
                eventLog.log(if (failed) LogCategory.Error else LogCategory.Watch, Summaries.watch(it))
            }
        }
        lightsRepository.start()
        weatherRepository.start()
        cameraRepository.start()
        tvPlayers.start()
        appScope.launch { tvPlayers.groups.collect { tvGroupsNow.value = it } }
        mediaBridge.start()
        stepReminders.start()
        haConnectionManager.start()
        watchSync.start()
        notificationForwarder.start()
    }
}
