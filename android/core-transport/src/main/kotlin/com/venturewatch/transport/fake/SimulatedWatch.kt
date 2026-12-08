package com.venturewatch.transport.fake

import com.venturewatch.protocol.Ack
import com.venturewatch.protocol.Command
import com.venturewatch.protocol.CommandOp
import com.venturewatch.protocol.Entities
import com.venturewatch.protocol.EntityInfo
import com.venturewatch.protocol.Hello
import com.venturewatch.protocol.Notify
import com.venturewatch.protocol.NotifyClear
import com.venturewatch.protocol.ProtocolVersion
import com.venturewatch.protocol.StateUpdate
import com.venturewatch.protocol.Time
import com.venturewatch.protocol.WatchMessage
import com.venturewatch.transport.FrameLink
import com.venturewatch.transport.MessageChannel
import com.venturewatch.transport.SendResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Everything the simulated watch has received, as the real watch would keep it. */
data class VirtualWatchState(
    val connected: Boolean = false,
    val phoneName: String? = null,
    /** Newest first, at most [SimulatedWatch.MAX_NOTIFICATIONS]. */
    val notifications: List<Notify> = emptyList(),
    /** How many times the watch has vibrated, and for which priority last. */
    val vibrations: Int = 0,
    val lastVibrationPrio: Int? = null,
    val entities: List<EntityInfo> = emptyList(),
    val states: Map<String, StateUpdate> = emptyMap(),
    val time: Time? = null,
    /** Value of the watch's clock (ms) when [time] arrived. */
    val timeReceivedAtMs: Long = 0,
    /** Entity with a command in flight; its state on screen does not change until a `state` arrives. */
    val sending: String? = null,
    /** Result of the last command, for the user ("Not sent: ha_offline"). */
    val lastCommand: String? = null
) {
    /** Local time on the watch now, in epoch seconds, or null before the first `time`. */
    fun localEpochSeconds(nowMs: Long): Long? =
        time?.let { it.epoch + it.tzOffsetMin * 60L + (nowMs - timeReceivedAtMs) / 1000 }
}

/**
 * A watch in-process: the peer of the phone's [MessageChannel], following
 * docs/protocol.md exactly, so the app runs end to end without hardware.
 */
class SimulatedWatch(
    private val scope: CoroutineScope,
    val name: String = "Virtual Watch",
    val firmware: String = "virtual-1",
    val battery: Int = 87,
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    private val _state = MutableStateFlow(VirtualWatchState())
    val state: StateFlow<VirtualWatchState> = _state.asStateFlow()

    private var channel: MessageChannel? = null

    /** Messages received, oldest first, for tests and the debug screen. */
    val received = mutableListOf<WatchMessage>()

    internal fun attach(link: FrameLink, connScope: CoroutineScope) {
        val ch = MessageChannel(link, connScope)
        channel = ch
        connScope.launch { ch.incoming.collect { handle(ch, it) } }
        _state.update { it.copy(connected = true, sending = null) }
    }

    /** For BLE transport tests: the simulated watch behind a fake GATT client. */
    fun attachForTest(link: FrameLink, connScope: CoroutineScope) = attach(link, connScope)

    fun detachForTest() = detach()

    internal fun detach() {
        channel?.close()
        channel = null
        _state.update { it.copy(connected = false, sending = null) }
    }

    private suspend fun handle(ch: MessageChannel, msg: WatchMessage) {
        synchronized(received) { received += msg }
        when (msg) {
            is Hello -> {
                ch.respond(msg, ok = true)
                _state.update { it.copy(phoneName = msg.name) }
                scope.launch {
                    ch.send(
                        Hello(0, v = ProtocolVersion.CURRENT, name = name, caps = listOf("notify", "lights", "vibrate"))
                    )
                }
            }

            is Notify -> {
                _state.update { s ->
                    val others = s.notifications.filter { msg.tag == null || it.tag != msg.tag }
                    s.copy(
                        notifications = (listOf(msg) + others).take(MAX_NOTIFICATIONS),
                        vibrations = if (msg.prio >= Notify.PRIO_NORMAL) s.vibrations + 1 else s.vibrations,
                        lastVibrationPrio = if (msg.prio >= Notify.PRIO_NORMAL) msg.prio else s.lastVibrationPrio
                    )
                }
                ch.respond(msg, ok = true)
            }

            is NotifyClear -> {
                _state.update { s -> s.copy(notifications = s.notifications.filter { it.tag != msg.tag }) }
                ch.respond(msg, ok = true)
            }

            is Entities -> {
                val items = msg.items.filter { it.kind == EntityInfo.KIND_LIGHT }
                val ids = items.map { it.eid }.toSet()
                _state.update { s -> s.copy(entities = items, states = s.states.filterKeys { it in ids }) }
                ch.respond(msg, ok = true)
            }

            is StateUpdate -> {
                _state.update { s ->
                    if (s.entities.none { it.eid == msg.eid }) {
                        s
                    } else {
                        s.copy(
                            states = s.states + (msg.eid to msg),
                            sending = if (s.sending ==
                                msg.eid
                            ) {
                                null
                            } else {
                                s.sending
                            }
                        )
                    }
                }
                ch.respond(msg, ok = true)
            }

            is Time -> {
                _state.update { it.copy(time = msg, timeReceivedAtMs = clockMs()) }
                ch.respond(msg, ok = true)
            }

            is Command -> ch.respond(msg, ok = false, err = Ack.ERR_UNKNOWN_TYPE)

            // watch → phone only
            else -> Unit
        }
    }

    // --- Buttons on the watch -------------------------------------------------

    fun toggle(eid: String) = command(Command(0, eid, CommandOp.Toggle))

    /** [up]: next 10% step up, else down; down from 10% turns the light off. */
    fun stepBrightness(eid: String, up: Boolean) {
        val current = _state.value.states[eid]
        val now = if (current?.on == true) current.bri ?: 100 else 0
        val next = if (up) (now / STEP + 1) * STEP else (now - 1).floorDiv(STEP) * STEP
        val bri = next.coerceIn(0, 100)
        command(Command(0, eid, CommandOp.Set, on = if (bri == 0) false else null, bri = bri.takeIf { it > 0 }))
    }

    fun dismissNotification() {
        _state.update { it.copy(notifications = it.notifications.drop(1)) }
    }

    private fun command(cmd: Command) {
        val ch = channel ?: run {
            _state.update { it.copy(lastCommand = "Not sent: not connected") }
            return
        }
        _state.update { it.copy(sending = cmd.eid, lastCommand = null) }
        scope.launch {
            val result = ch.send(cmd)
            _state.update { s ->
                s.copy(
                    sending = if (result == SendResult.Ok) s.sending else null,
                    lastCommand = when (result) {
                        SendResult.Ok -> "Sent"
                        is SendResult.Rejected -> "Not sent: ${result.err ?: "rejected"}"
                        SendResult.TimedOut -> "Not sent: no answer"
                        SendResult.NotConnected -> "Not sent: not connected"
                    }
                )
            }
        }
    }

    companion object {
        const val MAX_NOTIFICATIONS = 5
        const val STEP = 10
    }
}
