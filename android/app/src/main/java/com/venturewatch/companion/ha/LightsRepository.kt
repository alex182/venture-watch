package com.venturewatch.companion.ha

import com.venturewatch.companion.watch.LightControl
import com.venturewatch.ha.Brightness
import com.venturewatch.ha.EntityState
import com.venturewatch.ha.HaConnectionState
import com.venturewatch.ha.HaWebSocketClient
import com.venturewatch.ha.ServiceTarget
import com.venturewatch.ha.asStateChanged
import com.venturewatch.protocol.Command
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Current state of every `light.*`, `switch.*` and `lock.*` entity, from `get_states` on each (re)connect and
 * `state_changed` events after that. The UI and the watch only ever show this state
 * (no optimistic updates). Shared by the Lights screen (T7) and the watch pipeline (T13).
 */
class LightsRepository(
    private val client: HaWebSocketClient,
    private val scope: CoroutineScope,
    /** Each light or lock `state_changed` from HA, summarized (T14 log). */
    private val onEvent: (String) -> Unit = {}
) : LightControl {
    private val _lights = MutableStateFlow<Map<String, EntityState>>(emptyMap())
    val lights: StateFlow<Map<String, EntityState>> = _lights.asStateFlow()

    fun start() {
        scope.launch {
            client.subscribeEvents("state_changed").collect { event ->
                val change = event.asStateChanged() ?: return@collect
                if (!isControllable(change.entityId)) return@collect
                val new = change.newState
                onEvent(
                    "HA event: ${change.entityId} " + when {
                        new == null -> "removed"
                        new.isLock -> new.state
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
            _lights.value = all.filter { isControllable(it.entityId) }.associateBy { it.entityId }
        }
    }

    override suspend fun toggle(entityId: String) =
        client.callService(domainOf(entityId), "toggle", target = ServiceTarget(entityId))

    override suspend fun lock(entityId: String) = client.callService("lock", "lock", target = ServiceTarget(entityId))

    override suspend fun unlock(entityId: String) =
        client.callService("lock", "unlock", target = ServiceTarget(entityId))

    override suspend fun turnOn(entityId: String) =
        client.callService(domainOf(entityId), "turn_on", target = ServiceTarget(entityId))

    override suspend fun turnOff(entityId: String) =
        client.callService(domainOf(entityId), "turn_off", target = ServiceTarget(entityId))

    /** HA's `brightness_pct` 0 also turns the light off. */
    override suspend fun setBrightnessPercent(entityId: String, percent: Int) = client.callService(
        "light",
        "turn_on",
        buildJsonObject { put("brightness_pct", percent.coerceIn(0, 100)) },
        ServiceTarget(entityId)
    )

    /**
     * One of the watch's few colors ([Command.COLORS]). Warm and cool use the color temperature
     * when the light has one, otherwise an RGB tint; red, green and blue need RGB.
     */
    override suspend fun setColor(entityId: String, color: String) {
        val ct = _lights.value[entityId]?.supportsColorTemp == true
        val data = buildJsonObject {
            when (color) {
                Command.COLOR_WARM -> if (ct) put("color_temp_kelvin", WARM_K) else rgb(255, 170, 90)
                Command.COLOR_COOL -> if (ct) put("color_temp_kelvin", COOL_K) else rgb(255, 255, 255)
                Command.COLOR_RED -> rgb(255, 0, 0)
                Command.COLOR_GREEN -> rgb(0, 255, 0)
                Command.COLOR_BLUE -> rgb(0, 0, 255)
                else -> throw IllegalArgumentException("unknown color $color")
            }
        }
        client.callService("light", "turn_on", data, ServiceTarget(entityId))
    }

    private fun JsonObjectBuilder.rgb(r: Int, g: Int, b: Int) = putJsonArray("rgb_color") {
        add(JsonPrimitive(r))
        add(JsonPrimitive(g))
        add(JsonPrimitive(b))
    }

    companion object {
        const val WARM_K = 2700
        const val COOL_K = 5000

        /** Domains the app shows and controls: lights, switches and door locks. */
        val DOMAINS = setOf("light", "switch", "lock")

        /** `light`, `switch` or `lock`: also the HA service domain for toggle / turn_on / turn_off. */
        fun domainOf(entityId: String) = entityId.substringBefore('.')

        fun isControllable(entityId: String) = entityId.substringBefore('.') in DOMAINS

        fun percentOf(state: EntityState): Int? = state.brightness?.let(Brightness::haToPercent)
    }
}
