package com.venturewatch.companion.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.venturewatch.companion.VentureApplication
import com.venturewatch.companion.bridge.BridgeService
import com.venturewatch.companion.data.TransportKind
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Debug builds only. Saves the Home Assistant URL from the intent and the token from
 * a file pushed with `adb push` to the app's external files dir, then deletes that file.
 * The token is never logged and never passed as an intent extra.
 */
class DebugConfigureReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_TEST_NOTIFY) return sendTestNotification(context)
        if (intent.action == ACTION_E2E) return e2e(context, intent)
        val url = intent.getStringExtra("url") ?: return
        val allowHttp = intent.getBooleanExtra("allow_http", false)
        val file = File(context.getExternalFilesDir(null), TOKEN_FILE)
        val pending = goAsync()
        val container = (context.applicationContext as VentureApplication).container
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val token = file.takeIf { it.exists() }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
                container.settingsRepository.save(url, allowHttp, token)
                Log.i(
                    TAG,
                    "configured url=$url allowHttp=$allowHttp token=${if (token != null) "updated" else "unchanged"}"
                )
            } finally {
                file.delete()
                pending.finish()
            }
        }
    }

    /** Sends the Watch tab's test notification, for checking the bridge in the background (T11). */
    private fun sendTestNotification(context: Context) {
        val container = (context.applicationContext as VentureApplication).container
        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                Log.i(
                    TAG,
                    "test notification: ${container.watchSync.sendTestNotification()}, " +
                        "ha=${container.haClient.state.value}, watch=${container.watchManager.state.value}"
                )
            } finally {
                pending.finish()
            }
        }
    }

    /**
     * Steps for scripts/e2e.sh (T16). `--es op` is one of:
     * - `setup`: `--es transport virtual|bluetooth`, `--es favorites light.a,light.b` (replaces the list),
     *   `--es weather weather.x` (or `none`)
     * - `start_bridge`: starts BridgeService (the app must be on screen, as when the user does it)
     * - `connect_watch`: connects the selected watch
     * - `watch_toggle`: `--es eid light.x`, pressed on the virtual watch
     * - `dump`: logs what the virtual watch has received
     * Each logs one `VentureE2E` line starting with `op=<op> seq=<seq>` (`--es seq`, echoed back). No secrets are involved or logged.
     */
    private fun e2e(context: Context, intent: Intent) {
        val container = (context.applicationContext as VentureApplication).container
        val op = intent.getStringExtra("op") ?: return
        val seq = intent.getStringExtra("seq") ?: "-"
        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            val result = try {
                when (op) {
                    "setup" -> {
                        intent.getStringExtra("transport")?.let { t ->
                            container.watchSettings.setTransport(
                                if (t == "virtual") TransportKind.Virtual else TransportKind.Bluetooth
                            )
                        }
                        intent.getStringExtra("favorites")?.let { list ->
                            val wanted = list.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                            container.favoritesRepository.favorites.first().forEach {
                                container.favoritesRepository.remove(it)
                            }
                            wanted.forEach { container.favoritesRepository.add(it) }
                        }
                        intent.getStringExtra("weather")?.let { w ->
                            container.weatherSettings.setEntityId(w.takeIf { it != "none" })
                        }
                        "transport=${container.watchSettings.transport.first()} " +
                            "favorites=${container.favoritesRepository.favorites.first()}"
                    }

                    "start_bridge" -> {
                        BridgeService.start(context)
                        "started"
                    }

                    "connect_watch" -> {
                        container.watchManager.connect()
                        "connecting"
                    }

                    "watch_toggle" -> {
                        val eid = intent.getStringExtra("eid") ?: error("eid missing")
                        container.virtualWatch.watch.toggle(eid)
                        "pressed $eid"
                    }

                    "dump" -> {
                        val w = container.virtualWatch.watch.state.value
                        val link = container.watchManager.state.value::class.simpleName
                        "ha=${container.haClient.state.value} link=$link " +
                            "bridge=${container.bridgeStatus.running.value} " +
                            "notifications=${w.notifications.map { it.title }} " +
                            "states=${w.states.values.map { "${it.eid}:${it.st ?: if (it.on) "on" else "off"}" }} " +
                            "confirm=${w.confirmUnlock} wake=${w.wakeSeconds} lock=${w.autoLockSeconds} " +
                            "weather=${w.weather?.let { x ->
                                "${x.temp}${x.unit}|${x.cond}|${x.days.joinToString(",") {
                                    "${it.d}:${it.cond}:${it.hi}/${it.lo}"
                                }}"
                            }}"
                    }

                    else -> "unknown op"
                }
            } catch (e: Exception) {
                "failed: ${e::class.simpleName}: ${e.message}"
            }
            Log.i(E2E_TAG, "op=$op seq=$seq $result")
            pending.finish()
        }
    }

    companion object {
        const val ACTION_E2E = "com.venturewatch.companion.DEBUG_E2E"
        private const val E2E_TAG = "VentureE2E"
        const val ACTION_TEST_NOTIFY = "com.venturewatch.companion.DEBUG_TEST_NOTIFY"
        const val TOKEN_FILE = "ha-token.txt"
        private const val TAG = "VentureDebug"
    }
}
