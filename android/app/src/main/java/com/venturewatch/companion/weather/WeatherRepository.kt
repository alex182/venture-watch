package com.venturewatch.companion.weather

import com.venturewatch.ha.EntityState
import com.venturewatch.ha.HaConnectionState
import com.venturewatch.ha.HaWebSocketClient
import com.venturewatch.ha.ServiceTarget
import com.venturewatch.ha.asStateChanged
import com.venturewatch.protocol.Hourly
import com.venturewatch.protocol.Weather
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The weather for the watch, from the HA `weather.*` entity in [entityId]. Current conditions
 * follow the entity's state changes; the daily and hourly forecasts (`weather.get_forecasts`) are fetched
 * on connect and at most every [FORECAST_REFRESH_MS]. [report] is null when none is chosen.
 */
class WeatherRepository(
    private val scope: CoroutineScope,
    private val ha: HaWebSocketClient,
    private val entityId: Flow<String?>,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {}
) {
    private val _report = MutableStateFlow<Weather?>(null)
    val report: StateFlow<Weather?> = _report.asStateFlow()

    /** The hourly forecast, one entry per day of [report] (same order); empty when none. */
    private val _hourly = MutableStateFlow<List<Hourly>>(emptyList())
    val hourly: StateFlow<List<Hourly>> = _hourly.asStateFlow()

    /** Every `weather.*` entity in HA, for the Settings picker. */
    private val _choices = MutableStateFlow<List<EntityState>>(emptyList())
    val choices: StateFlow<List<EntityState>> = _choices.asStateFlow()

    private var forecast: JsonArray? = null
    private var hourlyForecast: JsonArray? = null
    private var forecastFor: String? = null
    private var forecastAt = 0L

    fun start() {
        scope.launch {
            combine(ha.state, entityId) { s, id ->
                (s == HaConnectionState.Connected) to id
            }.collectLatest { (up, id) ->
                if (id == null) { // cleared at once, even offline
                    _report.value = null
                    _hourly.value = emptyList()
                }
                if (!up) return@collectLatest
                val all = runCatching { ha.getStates() }.getOrNull() ?: return@collectLatest
                _choices.value = all.filter { it.domain == DOMAIN }.sortedBy { it.displayName.lowercase() }
                if (id == null) return@collectLatest
                coroutineScope {
                    launch {
                        ha.subscribeEvents("state_changed").mapNotNull { it.asStateChanged() }
                            .filter { it.entityId == id }
                            .collect { change -> change.newState?.let { update(id, it) } }
                    }
                    all.firstOrNull { it.entityId == id }?.let { update(id, it) }
                        ?: log("weather: $id is not in Home Assistant")
                    while (true) {
                        delay(FORECAST_REFRESH_MS)
                        runCatching { ha.getStates() }.getOrNull()?.firstOrNull { it.entityId == id }
                            ?.let { update(id, it) }
                    }
                }
            }
        }
    }

    private suspend fun update(id: String, entity: EntityState) {
        val now = clockMs()
        if (forecastFor != id || now - forecastAt >= FORECAST_MIN_GAP_MS) {
            forecast = fetchForecast(id, "daily")
            hourlyForecast = fetchForecast(id, "hourly")
            forecastFor = id
            forecastAt = now
        }
        val z = zone()
        val at = Instant.ofEpochMilli(now).atZone(z)
        _hourly.value = WeatherBuilder.hourly(forecast, hourlyForecast, z, at)
        _report.value = WeatherBuilder.build(entity, forecast, z, at.toLocalDate())
    }

    /** [type] is `daily` or `hourly`; null when the entity doesn't offer it. */
    private suspend fun fetchForecast(id: String, type: String): JsonArray? = runCatching {
        val response = ha.callServiceForResponse(
            DOMAIN,
            "get_forecasts",
            buildJsonObject { put("type", type) },
            ServiceTarget(id)
        )
        ((response?.get(id) as? JsonObject)?.get("forecast") as? JsonArray)
    }.onFailure { log("weather: no $type forecast for $id (${it.message})") }.getOrNull()

    companion object {
        const val DOMAIN = "weather"
        const val FORECAST_REFRESH_MS = 30 * 60 * 1000L
        const val FORECAST_MIN_GAP_MS = 10 * 60 * 1000L
    }
}
