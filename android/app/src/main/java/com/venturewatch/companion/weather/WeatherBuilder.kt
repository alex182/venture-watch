package com.venturewatch.companion.weather

import com.venturewatch.ha.EntityState
import com.venturewatch.protocol.Weather
import com.venturewatch.protocol.WeatherDay
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull

/** Turns a HA weather entity and its daily forecast into the watch's `weather` message. */
object WeatherBuilder {
    /** HA's condition ids in short words that fit the watch (at most 14 characters). */
    fun conditionText(condition: String): String = when (condition) {
        "clear-night" -> "Clear"
        "cloudy" -> "Cloudy"
        "exceptional" -> "Extreme"
        "fog" -> "Fog"
        "hail" -> "Hail"
        "lightning" -> "Storms"
        "lightning-rainy" -> "Storms, rain"
        "partlycloudy" -> "Partly cloudy"
        "pouring" -> "Heavy rain"
        "rainy" -> "Rain"
        "snowy" -> "Snow"
        "snowy-rainy" -> "Sleet"
        "sunny" -> "Sunny"
        "windy" -> "Windy"
        "windy-variant" -> "Windy, cloudy"
        "unavailable", "unknown", "" -> "No data"
        else -> condition.replace('-', ' ').replaceFirstChar { it.uppercase() }
    }

    /**
     * [forecast] is the `forecast` array from `weather.get_forecasts` (type daily), or null if
     * HA has none. Days before [today] are skipped; [today] is "Today", the rest are weekdays.
     */
    fun build(entity: EntityState, forecast: JsonArray?, zone: ZoneId, today: LocalDate): Weather {
        val unit = if (entity.attributes["temperature_unit"].text()?.contains("F") == true) {
            Weather.UNIT_F
        } else {
            Weather.UNIT_C
        }
        val days = forecast.orEmpty().mapNotNull { it as? JsonObject }.mapNotNull { day ->
            val date = day["datetime"].text()?.let { parseDate(it, zone) } ?: return@mapNotNull null
            if (date.isBefore(today)) return@mapNotNull null
            WeatherDay(
                d = if (date == today) "Today" else date.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.ENGLISH),
                cond = conditionText(day["condition"].text() ?: ""),
                hi = day["temperature"].number(),
                lo = day["templow"].number()
            )
        }.take(3)
        return Weather(
            0,
            cond = conditionText(if (entity.isAvailable) entity.state else "unavailable"),
            temp = entity.attributes["temperature"].number(),
            unit = unit,
            days = days
        )
    }

    private fun parseDate(text: String, zone: ZoneId): LocalDate? = runCatching {
        OffsetDateTime.parse(text).atZoneSameInstant(zone).toLocalDate()
    }.getOrElse { runCatching { LocalDate.parse(text.take(10)) }.getOrNull() }

    private fun Any?.text(): String? = (this as? JsonPrimitive)?.contentOrNull

    private fun Any?.number(): Int? = (this as? JsonPrimitive)?.let {
        it.doubleOrNull
            ?: it.contentOrNull?.toDoubleOrNull()
    }
        ?.takeIf { it.isFinite() }?.roundToInt()
}
