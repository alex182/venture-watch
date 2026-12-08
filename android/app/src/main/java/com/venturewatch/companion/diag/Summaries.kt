package com.venturewatch.companion.diag

import com.venturewatch.ha.HaConnectionState
import com.venturewatch.protocol.Ack
import com.venturewatch.protocol.Command
import com.venturewatch.protocol.Entities
import com.venturewatch.protocol.Hello
import com.venturewatch.protocol.Notify
import com.venturewatch.protocol.NotifyClear
import com.venturewatch.protocol.Ping
import com.venturewatch.protocol.Pong
import com.venturewatch.protocol.StateUpdate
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
