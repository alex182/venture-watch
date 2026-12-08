package com.venturewatch.companion

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import com.venturewatch.companion.bridge.BridgeSettings
import com.venturewatch.companion.bridge.BridgeStatus
import com.venturewatch.companion.bridge.LastNotification
import com.venturewatch.companion.data.AndroidKeystoreKey
import com.venturewatch.companion.data.EncryptedSecretStore
import com.venturewatch.companion.data.FavoritesRepository
import com.venturewatch.companion.data.SecretStore
import com.venturewatch.companion.data.SettingsRepository
import com.venturewatch.companion.data.WatchSettingsRepository
import com.venturewatch.companion.ha.HaConnectionManager
import com.venturewatch.companion.ha.LightsRepository
import com.venturewatch.companion.ha.connectionWanted
import com.venturewatch.companion.notify.NotificationForwarder
import com.venturewatch.companion.notify.NotifyMapping
import com.venturewatch.companion.notify.NotifyStore
import com.venturewatch.companion.notify.PhoneNotifications
import com.venturewatch.companion.ui.settings.ApiChecker
import com.venturewatch.companion.watch.WatchManager
import com.venturewatch.companion.watch.WatchSync
import com.venturewatch.ha.HaConnectionState
import com.venturewatch.ha.HaRestClient
import com.venturewatch.ha.HaWebSocketClient
import com.venturewatch.transport.WatchLinkState
import com.venturewatch.transport.ble.AndroidGattFactory
import com.venturewatch.transport.ble.BleScanner
import com.venturewatch.transport.ble.BleWatchTransport
import com.venturewatch.transport.fake.FakeWatchTransport
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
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

    val haRestClient = HaRestClient(httpClient)

    val apiChecker = ApiChecker { url, token -> haRestClient.checkApi(url, token) }

    /** Lives as long as the process. Connections are kept up only while wanted (see [connectionWanted]). */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val haClient = HaWebSocketClient(httpClient, appScope)

    val favoritesRepository = FavoritesRepository(app.settingsStore)

    val lightsRepository = LightsRepository(haClient, appScope)

    /** True while an activity of the app is started (on screen). Set by MainActivity. */
    val uiVisible = MutableStateFlow(false)

    val bridgeStatus = BridgeStatus()

    val bridgeSettings = BridgeSettings(app.settingsStore)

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
        onEvent = { android.util.Log.i("VentureBle", it.toString()) },
        onLog = { android.util.Log.i("VentureBle", it) }
    )

    val watchManager = WatchManager(
        appScope,
        watchSettings,
        virtual = virtualWatch,
        bluetooth = bleTransport,
        defaultKind = watchSettings.default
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
        log = { android.util.Log.i("VentureNotify", it) }
    )

    val watchSync = WatchSync(
        appScope,
        watchManager,
        favoritesRepository.favorites,
        lightsRepository.lights,
        status = bridgeStatus,
        onReady = { notificationForwarder.onWatchReady() },
        lightControl = lightsRepository,
        haConnected = { haClient.state.value == HaConnectionState.Connected }
    )

    fun start() {
        lightsRepository.start()
        haConnectionManager.start()
        watchSync.start()
        notificationForwarder.start()
    }
}
