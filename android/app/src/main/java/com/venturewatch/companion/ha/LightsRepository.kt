package com.venturewatch.companion.ha

import com.venturewatch.companion.watch.LightControl
import com.venturewatch.ha.Brightness
import com.venturewatch.ha.EntityState
import com.venturewatch.ha.HaConnectionState
import com.venturewatch.ha.HaWebSocketClient
import com.venturewatch.ha.ServiceTarget
import com.venturewatch.ha.asStateChanged
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Current state of every `light.*` entity, from `get_states` on each (re)connect and
 * `state_changed` events after that. The UI and the watch only ever show this state
 * (no optimistic updates). Shared by the Lights screen (T7) and the watch pipeline (T13).
 */
class LightsRepository(
    private val client: HaWebSocketClient,
    private val scope: CoroutineScope,
    /** Each light `state_changed` from HA, summarized (T14 log). */
    private val onEvent: (String) -> Unit = {}
) : LightControl {
    private val _lights = MutableStateFlow<Map<String, EntityState>>(emptyMap())
    val lights: StateFlow<Map<String, EntityState>> = _lights.asStateFlow()

    fun start() {
        scope.launch {
            client.subscribeEvents("state_changed").collect { event ->
                val change = event.asStateChanged() ?: return@collect
                if (!change.entityId.startsWith("light.")) return@collect
                val new = change.newState
                onEvent(
                    "HA event: ${change.entityId} " + when {
                        new == null -> "removed"
                        new.isOn -> "on" + (percentOf(new)?.let { " $it%" } ?: "")
                        else -> new.state
                    }
                )
                _lights.update { map ->
                    if (new == null) map - change.entityId else map + (change.entityId to new)
                }
            }
        }
        scope.launch {
            client.state.collect { state ->
                if (state == HaConnectionState.Connected) refresh()
            }
        }
    }

    suspend fun refresh() {
        runCatching { client.getStates() }.onSuccess { all ->
            _lights.value = all.filter { it.entityId.startsWith("light.") }.associateBy { it.entityId }
        }
    }

    override suspend fun toggle(entityId: String) =
        client.callService("light", "toggle", target = ServiceTarget(entityId))

    override suspend fun turnOn(entityId: String) =
        client.callService("light", "turn_on", target = ServiceTarget(entityId))

    override suspend fun turnOff(entityId: String) =
        client.callService("light", "turn_off", target = ServiceTarget(entityId))

    /** HA's `brightness_pct` 0 also turns the light off. */
    override suspend fun setBrightnessPercent(entityId: String, percent: Int) = client.callService(
        "light",
        "turn_on",
        buildJsonObject { put("brightness_pct", percent.coerceIn(0, 100)) },
        ServiceTarget(entityId)
    )

    companion object {
        fun percentOf(state: EntityState): Int? = state.brightness?.let(Brightness::haToPercent)
    }
}
