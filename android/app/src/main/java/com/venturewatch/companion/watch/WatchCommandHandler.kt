package com.venturewatch.companion.watch

import com.venturewatch.ha.EntityState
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
    suspend fun lock(entityId: String)
    suspend fun unlock(entityId: String)
    suspend fun setColor(entityId: String, color: String)
}

/**
 * Runs `cmd` messages from the watch against Home Assistant (docs/protocol.md "cmd").
 * Locks (`lock.*`) follow [handleLock]. Lights and switches (`switch.*`, on/off only) share the rest.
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
    private val debounceMs: Long = DEBOUNCE_MS,
    /** HA's current state of an entity, for deciding what a lock `toggle` does. */
    private val stateOf: suspend (String) -> EntityState? = { null },
    /** The phone setting "Allow unlocking from the watch". */
    private val allowUnlock: suspend () -> Boolean = { true }
) {
    private class Pending(var latest: Command, val waiting: MutableList<Command>)

    private val mutex = Mutex()
    private val pendingSets = mutableMapOf<String, Pending>()

    suspend fun handle(cmd: Command) {
        if (cmd.eid.startsWith(LOCK_PREFIX)) return handleLock(cmd)
        val problem = when {
            !isFavorite(cmd.eid) -> Ack.ERR_UNKNOWN_ENTITY

            cmd.op == CommandOp.Set && cmd.on == null && cmd.bri == null && cmd.color == null -> Ack.ERR_BAD_FIELD

            cmd.color?.let { !colorSupported(cmd.eid, it) } == true -> Ack.ERR_BAD_FIELD

            cmd.bri != null && cmd.bri !in 0..100 -> Ack.ERR_BAD_FIELD

            cmd.bri != null && cmd.eid.startsWith(SWITCH_PREFIX) -> Ack.ERR_BAD_FIELD

            // no brightness
            !haConnected() -> Ack.ERR_HA_OFFLINE

            else -> null
        }
        if (problem != null) return finish(listOf(cmd), cmd, problem)

        when {
            // Toggles and colors go at once; only brightness/on-off sets are coalesced.
            cmd.op == CommandOp.Toggle || cmd.color != null -> scope.launch { finish(listOf(cmd), cmd, call(cmd)) }

            else -> mutex.withLock {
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

    /**
     * Locks: `set` with `on:true` locks and `on:false` unlocks. `toggle` only ever locks: on a
     * locked lock it is refused (`bad_field`), so a watch showing a stale state can't unlock
     * the door by mistake; unlocking must say so (`set` `on:false`). Never coalesced. While the lock is
     * moving the answer is `busy`. Unlocking can be turned off on the phone (`not_allowed`).
     */
    private suspend fun handleLock(cmd: Command) {
        val current = stateOf(cmd.eid)
        val unlock: Boolean? = when (cmd.op) {
            CommandOp.Toggle -> false
            CommandOp.Set -> cmd.on?.not()
        }
        val problem = when {
            !isFavorite(cmd.eid) -> Ack.ERR_UNKNOWN_ENTITY
            cmd.op == CommandOp.Set && (cmd.on == null || cmd.bri != null) -> Ack.ERR_BAD_FIELD
            cmd.op == CommandOp.Toggle && current?.isLocked == true -> Ack.ERR_BAD_FIELD
            !haConnected() -> Ack.ERR_HA_OFFLINE
            current == null || !current.isAvailable -> Ack.ERR_FAILED
            current?.state == "locking" || current?.state == "unlocking" -> Ack.ERR_BUSY
            unlock == true && !allowUnlock() -> Ack.ERR_NOT_ALLOWED
            else -> null
        }
        if (problem != null) return finish(listOf(cmd), cmd, problem)
        scope.launch {
            val err = attempt { if (unlock == true) lights.unlock(cmd.eid) else lights.lock(cmd.eid) }
            finish(listOf(cmd), cmd, err)
        }
    }

    private suspend fun flushSet(eid: String) {
        delay(debounceMs)
        val pending = mutex.withLock { pendingSets.remove(eid) } ?: return
        finish(pending.waiting, pending.latest, call(pending.latest))
    }

    /** Colors are for lights only: warm/cool need color temperature or RGB, the rest RGB. */
    private suspend fun colorSupported(eid: String, color: String): Boolean {
        if (eid.startsWith(SWITCH_PREFIX) || color !in Command.COLORS) return false
        val e = stateOf(eid) ?: return false
        return when (color) {
            Command.COLOR_WARM, Command.COLOR_COOL -> e.supportsColorTemp || e.supportsRgb
            else -> e.supportsRgb
        }
    }

    /** Returns null on success, else the ack error. */
    private suspend fun call(cmd: Command): String? = attempt {
        val bri = cmd.bri
        val color = cmd.color
        when {
            cmd.op == CommandOp.Toggle -> lights.toggle(cmd.eid)

            color != null -> {
                lights.setColor(cmd.eid, color)
                if (bri != null) lights.setBrightnessPercent(cmd.eid, bri)
            }

            cmd.on == false -> lights.turnOff(cmd.eid)

            bri != null -> lights.setBrightnessPercent(cmd.eid, bri)

            else -> lights.turnOn(cmd.eid)
        }
    }

    /** Runs one HA call; null on success, else the ack error. */
    private suspend fun attempt(block: suspend () -> Unit): String? = try {
        block()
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
        const val LOCK_PREFIX = "lock."
        const val SWITCH_PREFIX = "switch."
    }
}
