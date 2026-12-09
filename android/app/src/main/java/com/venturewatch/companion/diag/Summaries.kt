package com.venturewatch.companion.diag

import com.venturewatch.ha.HaConnectionState
import com.venturewatch.protocol.Ack
import com.venturewatch.protocol.Brightness
import com.venturewatch.protocol.CameraImage
import com.venturewatch.protocol.Cameras
import com.venturewatch.protocol.Command
import com.venturewatch.protocol.Entities
import com.venturewatch.protocol.FindPhone
import com.venturewatch.protocol.Hello
import com.venturewatch.protocol.Hourly
import com.venturewatch.protocol.Media
import com.venturewatch.protocol.MediaCommand
import com.venturewatch.protocol.Notify
import com.venturewatch.protocol.NotifyClear
import com.venturewatch.protocol.Ping
import com.venturewatch.protocol.PlayerCommand
import com.venturewatch.protocol.Players
import com.venturewatch.protocol.Pong
import com.venturewatch.protocol.Queue
import com.venturewatch.protocol.SnapRequest
import com.venturewatch.protocol.StateUpdate
import com.venturewatch.protocol.StepsDay
import com.venturewatch.protocol.Time
import com.venturewatch.protocol.WatchMessage
import com.venturewatch.protocol.WatchSettings
import com.venturewatch.protocol.Weather
import com.venturewatch.transport.SendResult
import com.venturewatch.transport.WatchLinkState

/** One-line, human-readable summaries for the log. Message bodies are shortened, never dumped. */
object Summaries {
    fun message(m: WatchMessage): String = when (m) {
        is Notify -> "notify \"${m.title.take(40)}\" (${m.body.length} chars, prio ${m.prio}${m.tag?.let {
            ", tag $it"
        } ?: ""})"

        is NotifyClear -> "notify_clear tag ${m.tag}"

        is Entities -> "entities: ${m.items.size} lights"

        is StateUpdate -> "state ${m.eid} ${if (m.on) "on" else "off"}${m.bri?.let { " $it%" } ?: ""}"

        is Time -> "time"

        is WatchSettings -> "settings: wake ${m.wakeS} s"

        is Media -> if (!m.active) {
            "media: nothing playing${if (m.access) "" else " (no notification access)"}"
        } else {
            "media: ${if (m.playing) "playing" else "paused"}, vol ${m.vol}%${if (m.muted) " muted" else ""}"
        }

        is MediaCommand -> "media ${m.op.name.lowercase()}${m.qid?.let { " $it" } ?: ""}"

        is Queue -> "queue: ${m.items.size} songs"

        is Players -> "TVs: " + m.items.joinToString(", ") { "${it.name} ${it.st}" }.ifEmpty { "none" }

        is Brightness -> "brightness ${m.pct}%${if (m.auto) " (auto)" else ""}"

        is PlayerCommand -> "TV ${m.eid} ${m.op.name.lowercase()}"

        is StepsDay -> "steps ${m.date}: ${m.total}"

        is FindPhone -> "find phone ${if (m.on) "on" else "off"}"

        is Cameras -> "cameras: ${m.items.size}"

        is SnapRequest -> "snap ${m.eid} ${m.w}x${m.h}"

        is CameraImage -> if (m.parts == 0) {
            "picture ${m.eid}: ${m.err}"
        } else {
            "picture ${m.eid} ${m.w}x${m.h} part ${m.part + 1} of ${m.parts}"
        }

        is Hourly -> "hourly forecast, day ${m.day}: ${m.hours.size} hours"

        is Weather -> if (m.cond.isEmpty()) "weather cleared" else "weather ${m.cond}, ${m.days.size} days"

        is Command -> "cmd ${m.op.name.lowercase()} ${m.eid}" +
            (m.on?.let { " on=$it" } ?: "") + (m.bri?.let { " bri=$it" } ?: "")

        is Ack -> "ack ${if (m.ok) "ok" else m.err}"

        is Hello -> "hello ${m.name}"

        is Ping -> "ping"

        is Pong -> "pong"
    }

    fun result(r: SendResult): String = when (r) {
        SendResult.Ok -> "ok"
        is SendResult.Rejected -> "rejected (${r.err ?: Ack.ERR_FAILED})"
        SendResult.TimedOut -> "no answer"
        SendResult.NotConnected -> "not connected"
    }

    fun ha(s: HaConnectionState): String = when (s) {
        HaConnectionState.Disconnected -> "Home Assistant disconnected"
        HaConnectionState.Connecting -> "Home Assistant connecting"
        HaConnectionState.Authenticating -> "Home Assistant signing in"
        HaConnectionState.Connected -> "Home Assistant connected"
        is HaConnectionState.AuthFailed -> "Home Assistant sign-in failed: ${s.reason}"
    }

    fun watch(s: WatchLinkState): String = when (s) {
        WatchLinkState.Disconnected -> "watch disconnected"
        WatchLinkState.Scanning -> "looking for the watch"
        WatchLinkState.Connecting -> "watch connecting"
        WatchLinkState.Pairing -> "watch pairing"
        is WatchLinkState.Connected -> "watch connected: ${s.info.name}"
        is WatchLinkState.Failed -> "watch connection failed: ${s.reason}"
    }
}
