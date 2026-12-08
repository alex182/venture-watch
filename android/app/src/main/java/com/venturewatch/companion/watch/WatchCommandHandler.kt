package com.venturewatch.companion.watch

import com.venturewatch.ha.HaCommandException
import com.venturewatch.ha.HaNotConnectedException
import com.venturewatch.protocol.Ack
import com.venturewatch.protocol.Command
import com.venturewatch.protocol.CommandOp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The Home Assistant calls a watch command can make. [com.venturewatch.companion.ha.LightsRepository] implements it. */
interface LightControl {
    suspend fun toggle(entityId: String)
    suspend fun turnOn(entityId: String)
    suspend fun turnOff(entityId: String)
    suspend fun setBrightnessPercent(entityId: String, percent: Int)
}

/**
 * Runs `cmd` messages from the watch against Home Assistant (docs/protocol.md "cmd").
 *
 * - `toggle` → `light.toggle`; `set` with `on:false` → `light.turn_off`; `set` with `bri` →
 *   `light.turn_on` with `brightness_pct`; `set` with only `on:true` → `light.turn_on`.
 * - A light that is not a favorite is `unknown_entity`; a `set` with neither field is `bad_field`;
 *   HA not connected is `ha_offline`; HA rejecting the call is `failed`.
 * - `set` commands for one light are coalesced: the first starts a [debounceMs] window, later ones in
 *   that window replace it, and only the latest is sent. Every coalesced command gets the same ack.
 *   The window is not restarted, so a steady stream of commands still reaches HA every [debounceMs].
 *
 * The watch shows the result only from the `state` that HA's `state_changed` produces.
 */
class WatchCommandHandler(
    private val scope: CoroutineScope,
    private val lights: LightControl,
    private val isFavorite: suspend (String) -> Boolean,
    private val haConnected: () -> Boolean,
    private val respond: suspend (Command, ok: Boolean, err: String?) -> Unit,
    private val onResult: suspend (Command, ok: Boolean, err: String?) -> Unit = { _, _, _ -> },
    private val debounceMs: Long = DEBOUNCE_MS
) {
    private class Pending(var latest: Command, val waiting: MutableList<Command>)

    private val mutex = Mutex()
    private val pendingSets = mutableMapOf<String, Pending>()

    suspend fun handle(cmd: Command) {
        val problem = when {
            !isFavorite(cmd.eid) -> Ack.ERR_UNKNOWN_ENTITY
            cmd.op == CommandOp.Set && cmd.on == null && cmd.bri == null -> Ack.ERR_BAD_FIELD
            cmd.bri != null && cmd.bri !in 0..100 -> Ack.ERR_BAD_FIELD
            !haConnected() -> Ack.ERR_HA_OFFLINE
            else -> null
        }
        if (problem != null) return finish(listOf(cmd), cmd, problem)

        when (cmd.op) {
            CommandOp.Toggle -> scope.launch { finish(listOf(cmd), cmd, call(cmd)) }

            CommandOp.Set -> mutex.withLock {
                val pending = pendingSets[cmd.eid]
                if (pending != null) {
                    pending.latest = cmd
                    pending.waiting += cmd
                } else {
                    pendingSets[cmd.eid] = Pending(cmd, mutableListOf(cmd))
                    scope.launch { flushSet(cmd.eid) }
                }
            }
        }
    }

    private suspend fun flushSet(eid: String) {
        delay(debounceMs)
        val pending = mutex.withLock { pendingSets.remove(eid) } ?: return
        finish(pending.waiting, pending.latest, call(pending.latest))
    }

    /** Returns null on success, else the ack error. */
    private suspend fun call(cmd: Command): String? = try {
        val bri = cmd.bri
        when {
            cmd.op == CommandOp.Toggle -> lights.toggle(cmd.eid)
            cmd.on == false -> lights.turnOff(cmd.eid)
            bri != null -> lights.setBrightnessPercent(cmd.eid, bri)
            else -> lights.turnOn(cmd.eid)
        }
        null
    } catch (_: TimeoutCancellationException) {
        Ack.ERR_FAILED // HA did not answer in time; not a cancellation of this handler
    } catch (e: CancellationException) {
        throw e
    } catch (_: HaNotConnectedException) {
        Ack.ERR_HA_OFFLINE
    } catch (_: HaCommandException) {
        Ack.ERR_FAILED
    }

    private suspend fun finish(acks: List<Command>, sent: Command, err: String?) {
        for (c in acks) respond(c, err == null, err)
        onResult(sent, err == null, err)
    }

    companion object {
        const val DEBOUNCE_MS = 250L
    }
}
