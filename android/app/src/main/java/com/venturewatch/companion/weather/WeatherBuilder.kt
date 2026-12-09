package com.venturewatch.companion.weather

import com.venturewatch.ha.EntityState
import com.venturewatch.protocol.Hourly
import com.venturewatch.protocol.Limits
import com.venturewatch.protocol.Weather
import com.venturewatch.protocol.WeatherDay
import com.venturewatch.protocol.WeatherHour
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull

/** Turns a HA weather entity and its forecasts into the watch's `weather` and `hourly` messages. */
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
     * At most [Limits.WEATHER_DAYS_MAX] days.
     */
    fun build(entity: EntityState, forecast: JsonArray?, zone: ZoneId, today: LocalDate): Weather {
        val unit = if (entity.attributes["temperature_unit"].text()?.contains("F") == true) {
            Weather.UNIT_F
        } else {
            Weather.UNIT_C
        }
        return Weather(
            0,
            cond = conditionText(if (entity.isAvailable) entity.state else "unavailable"),
            temp = entity.attributes["temperature"].number(),
            unit = unit,
            days = dailyDates(forecast, zone, today).map { (_, day) -> day }
        )
    }

    /**
     * One `hourly` message per day of [build]'s `days`, in the same order ([Hourly.day] is the
     * index). [hourly] is the `weather.get_forecasts` (type hourly) array, or null. Days without
     * hourly data get an empty list, so the watch drops anything it had for them. Hours that
     * have already passed are left out.
     */
    fun hourly(daily: JsonArray?, hourly: JsonArray?, zone: ZoneId, now: ZonedDateTime): List<Hourly> {
        val dates = dailyDates(daily, zone, now.toLocalDate()).map { it.first }
        val thisHour = now.withMinute(0).withSecond(0).withNano(0)
        val byDate = hourly.orEmpty().mapNotNull { it as? JsonObject }.mapNotNull { hour ->
            val at = hour["datetime"].text()?.let { parseTime(it, zone) } ?: return@mapNotNull null
            if (at.isBefore(thisHour)) return@mapNotNull null
            at to WeatherHour(
                h = at.hour,
                cond = conditionText(hour["condition"].text() ?: ""),
                temp = hour["temperature"].number(),
                pop = hour["precipitation_probability"].number()?.coerceIn(0, 100)
            )
        }.groupBy({ it.first.toLocalDate() }, { it.second })
        return dates.mapIndexed { i, date ->
            Hourly(0, day = i, hours = byDate[date].orEmpty().take(Limits.HOURS_MAX))
        }
    }

    private fun dailyDates(forecast: JsonArray?, zone: ZoneId, today: LocalDate): List<Pair<LocalDate, WeatherDay>> =
        forecast.orEmpty().mapNotNull { it as? JsonObject }.mapNotNull { day ->
            val date = day["datetime"].text()?.let { parseDate(it, zone) } ?: return@mapNotNull null
            if (date.isBefore(today)) return@mapNotNull null
            date to WeatherDay(
                d = if (date == today) "Today" else date.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.ENGLISH),
                cond = conditionText(day["condition"].text() ?: ""),
                hi = day["temperature"].number(),
                lo = day["templow"].number(),
                pop = day["precipitation_probability"].number()?.coerceIn(0, 100)
            )
        }.distinctBy { it.first }.take(Limits.WEATHER_DAYS_MAX)

    private fun parseTime(text: String, zone: ZoneId): ZonedDateTime? =
        runCatching { OffsetDateTime.parse(text).atZoneSameInstant(zone) }.getOrNull()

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
