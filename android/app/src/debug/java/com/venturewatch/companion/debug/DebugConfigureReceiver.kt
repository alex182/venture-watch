package com.venturewatch.companion.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.venturewatch.companion.VentureApplication
import com.venturewatch.companion.bridge.BridgeService
import com.venturewatch.companion.data.TransportKind
import com.venturewatch.protocol.MediaOp
import com.venturewatch.protocol.MessageCodec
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
     *   `--es weather weather.x` (or `none`), `--es tv media_player.a,media_player.b` (or `auto`)
     * - `start_bridge`: starts BridgeService (the app must be on screen, as when the user does it)
     * - `connect_watch`: connects the selected watch
     * - `watch_toggle`: `--es eid light.x`, pressed on the virtual watch
     * - `watch_snap`: `--es eid camera.x --es size 112x63`, a picture asked for by the virtual watch
     * - `watch_tv`: `--es eid media_player.x --es cmd toggle|next|prev|vol_up|vol_down|mute|power`, a TV button
     * - `ambient_lux`: `--es lux 0|1000|sensor`, a pretend light reading (or the real sensor again)
     * - `brightness`: `--es set auto|40`, as in Settings; `watch_brightness`: the same from the virtual watch
     * - `watch_find`: `--es on true|false`, the virtual watch's Find phone button
     * - `phone_find_stop`: Stop on the phone (as in the app or the notification)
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
                        intent.getStringExtra("tv")?.let { list ->
                            if (list == "auto") {
                                container.tvSettings.reset()
                            } else {
                                container.tvSettings.setChosen(
                                    list.split(',').map {
                                        it.trim()
                                    }.filter { it.isNotEmpty() }
                                )
                            }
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

                    "watch_find" -> {
                        val on = intent.getStringExtra("on") == "true"
                        container.virtualWatch.watch.findPhone(on)
                        "find phone $on"
                    }

                    "media_session_start" -> {
                        DebugMediaSession.start(context.applicationContext)
                        "pretend player started"
                    }

                    "media_session_stop" -> {
                        DebugMediaSession.stop()
                        "pretend player stopped"
                    }

                    "watch_media" -> {
                        val name = intent.getStringExtra("cmd") ?: error("cmd missing")
                        // The wire names: toggle, next, prev, vol_up, vol_down, mute.
                        val op = MessageCodec.json.decodeFromString(MediaOp.serializer(), "\"$name\"")
                        container.virtualWatch.watch.mediaCommand(op, intent.getStringExtra("qid")?.toLong())
                        "media $op"
                    }

                    "ambient_lux" -> {
                        val lux = intent.getStringExtra("lux")
                        container.ambientLight.testLux.value = lux?.takeIf { it != "sensor" }?.toFloat()
                        "pretend light ${lux ?: "sensor"}"
                    }

                    "brightness" -> {
                        when (val v = intent.getStringExtra("set") ?: error("set missing")) {
                            "auto" -> container.brightnessSettings.setAuto(true)
                            else -> container.brightnessSettings.setManual(v.toInt())
                        }
                        "brightness set"
                    }

                    "watch_brightness" -> {
                        val v = intent.getStringExtra("set") ?: error("set missing")
                        val now = container.virtualWatch.watch.state.value.brightness?.pct ?: 50
                        if (v == "auto") {
                            container.virtualWatch.watch.setBrightness(now, auto = true)
                        } else {
                            container.virtualWatch.watch.setBrightness(v.toInt(), auto = false)
                        }
                        "watch brightness $v"
                    }

                    "watch_tv" -> {
                        val eid = intent.getStringExtra("eid") ?: error("eid missing")
                        val name = intent.getStringExtra("cmd") ?: error("cmd missing")
                        val op = MessageCodec.json.decodeFromString(MediaOp.serializer(), "\"$name\"")
                        container.virtualWatch.watch.playerCommand(eid, op)
                        "TV $eid $op"
                    }

                    "tv_all" -> {
                        val q = (intent.getStringExtra("q") ?: "").lowercase()
                        container.tvPlayers.all.value.values
                            .filter { q in (it.entityId + " " + it.displayName).lowercase() }
                            .joinToString(" ; ") { e ->
                                val a = e.attributes
                                listOf(
                                    e.entityId, e.displayName, e.state, "app:${a["app_name"]}",
                                    "title:${a["media_title"]}",
                                    "src:${a["source"]}", "features:${a["supported_features"]}",
                                    "pic:${a["entity_picture"]?.toString()?.take(40)}", "dc:${a["device_class"]}"
                                ).joinToString("|")
                            }
                    }

                    "watch_steps" -> {
                        val date = intent.getStringExtra("date") ?: java.time.LocalDate.now().toString()
                        val hours = (intent.getStringExtra("hours") ?: error("hours missing")).split(',').map {
                            it.toInt()
                        }
                        container.virtualWatch.watch.sendSteps(date, hours)
                        "steps $date: ${hours.sum()}"
                    }

                    "steps_remind_now" -> container.stepReminders.remindNow()

                    "phone_find_stop" -> {
                        container.phoneFinder.stop("app")
                        "stopped on the phone"
                    }

                    "watch_snap" -> {
                        val eid = intent.getStringExtra("eid") ?: error("eid missing")
                        val (w, h) = (intent.getStringExtra("size") ?: "112x63").split('x').map { it.toInt() }
                        container.virtualWatch.watch.requestPicture(eid, w, h)
                        "asked for $eid ${w}x$h"
                    }

                    "dump" -> {
                        val w = container.virtualWatch.watch.state.value
                        val link = container.watchManager.state.value::class.simpleName
                        val media = w.media?.let { m ->
                            listOf(
                                "active:${m.active}", "access:${m.access}", "title:${m.title}",
                                "artist:${m.artist}", "playing:${m.playing}", "pos:${m.pos}", "dur:${m.dur}",
                                "vol:${m.vol}", "muted:${m.muted}", "art:${m.art}"
                            ).joinToString("|")
                        }
                        val playerOps = DebugMediaSession.ops.joinToString(",")
                        val phoneSteps = container.stepsStore.days.value.entries.sortedBy { it.key }
                            .joinToString(",") { "${it.key}:${it.value.sum()}" }
                        val brightness = w.brightness?.let { "${it.pct}:${if (it.auto) "auto" else "manual"}" }
                        val tvs = w.players.joinToString(",") { p ->
                            listOf(
                                p.eid, p.name, p.st, "app:${p.app}", "title:${p.title}", "sub:${p.sub}", "pos:${p.pos}",
                                "dur:${p.dur}", "vol:${p.vol}", "muted:${p.muted}", "art:${p.art}"
                            ).joinToString("|")
                        }
                        val queueItems = w.queue?.items?.joinToString(",") { "${it.qid}:${it.title}" }
                        val queue = w.queue?.let { "$queueItems|cur:${it.cur}" }
                        "ha=${container.haClient.state.value} link=$link " +
                            "bridge=${container.bridgeStatus.running.value} " +
                            "notifications=${w.notifications.map { it.title }} " +
                            "states=${w.states.values.map { "${it.eid}:${it.st ?: if (it.on) "on" else "off"}" }} " +
                            "confirm=${w.confirmUnlock} wake=${w.wakeSeconds} lock=${w.autoLockSeconds} " +
                            "weather=${w.weather?.let { x ->
                                "${x.temp}${x.unit}|${x.cond}|${x.days.joinToString(",") {
                                    "${it.d}:${it.cond}:${it.hi}/${it.lo}"
                                }}"
                            }} days=${w.weather?.days?.size ?: 0} " +
                            "hours=${w.hourly.toSortedMap().values.joinToString(",") { it.size.toString() }} " +
                            "cameras=${w.cameras.map { it.eid }} " +
                            "pictures=${w.pictures.map { (k, v) ->
                                "$k:${v.size}:${if (v.size > 1 && v[0] == 0xFF.toByte() && v[1] == 0xD8.toByte()) "jpeg" else "?"}"
                            }} " +
                            "picture_error=${w.pictureError} " +
                            "phone_ringing=${container.phoneFinder.ringing.value} " +
                            "watch_says_ringing=${w.phoneRinging} media=$media player=${DebugMediaSession.summary} " +
                            "player_ops=$playerOps queue=$queue step_goal=${w.stepGoal} phone_steps=$phoneSteps tvs=[$tvs] tv_result=${w.lastPlayerResult} brightness=$brightness media_access=${container.mediaBridge.access.value}"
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
