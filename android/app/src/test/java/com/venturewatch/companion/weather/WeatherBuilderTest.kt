package com.venturewatch.companion.weather

import com.venturewatch.ha.EntityState
import com.venturewatch.protocol.Hourly
import com.venturewatch.protocol.Weather
import com.venturewatch.protocol.WeatherDay
import com.venturewatch.protocol.WeatherHour
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WeatherBuilderTest {
    private val zone = ZoneId.of("America/Chicago")
    private val today = LocalDate.of(2026, 12, 8) // a Tuesday

    private fun entity(state: String, attrs: String) =
        EntityState("weather.home", state, "Home", null, emptyList(), Json.parseToJsonElement(attrs) as JsonObject)

    private fun forecast(json: String) = Json.parseToJsonElement(json) as JsonArray

    @Test
    fun currentConditionsAndDailyForecast() {
        val w = WeatherBuilder.build(
            entity("partlycloudy", """{"temperature":21.4,"temperature_unit":"°C"}"""),
            forecast(
                """[
                {"datetime":"2026-12-07T06:00:00+00:00","condition":"sunny","temperature":30,"templow":20},
                {"datetime":"2026-12-08T12:00:00-06:00","condition":"rainy","temperature":23.6,"templow":15.2},
                {"datetime":"2026-12-09T12:00:00-06:00","condition":"lightning-rainy","temperature":20,"templow":12},
                {"datetime":"2026-12-10","condition":"snowy-rainy","temperature":2,"templow":-3},
                {"datetime":"2026-12-11T12:00:00-06:00","condition":"sunny","temperature":5,"templow":0}
                ]"""
            ),
            zone,
            today
        )
        assertEquals(
            Weather(
                0,
                "Partly cloudy",
                temp = 21,
                unit = "C",
                days = listOf(
                    WeatherDay("Today", "Rain", 24, 15),
                    WeatherDay("Wed", "Storms, rain", 20, 12),
                    WeatherDay("Thu", "Sleet", 2, -3),
                    WeatherDay("Fri", "Sunny", 5, 0)
                )
            ),
            w
        )
    }

    @Test
    fun sevenDaysWithRainChance() {
        val days = (0..9).joinToString(",") { i ->
            val pop = if (i == 1) ""","precipitation_probability":40""" else ""
            """{"datetime":"${today.plusDays(i.toLong())}","condition":"sunny","temperature":$i$pop}"""
        }
        val w = WeatherBuilder.build(entity("sunny", "{}"), forecast("[$days]"), zone, today)
        assertEquals(listOf("Today", "Wed", "Thu", "Fri", "Sat", "Sun", "Mon"), w.days.map { it.d })
        assertEquals(listOf(null, 40, null, null, null, null, null), w.days.map { it.pop })
    }

    @Test
    fun hourlyIsGroupedByForecastDay() {
        val daily = forecast(
            """[
            {"datetime":"2026-12-08T12:00:00-06:00","condition":"rainy","temperature":24},
            {"datetime":"2026-12-09T12:00:00-06:00","condition":"sunny","temperature":20},
            {"datetime":"2026-12-10T12:00:00-06:00","condition":"sunny","temperature":20}
            ]"""
        )
        // UTC times: 21:00 UTC is 15:00 in Chicago; 06:00 UTC on the 9th is still the 8th there.
        val hourly = forecast(
            """[
            {"datetime":"2026-12-08T19:00:00+00:00","condition":"sunny","temperature":10},
            {"datetime":"2026-12-08T21:00:00+00:00","condition":"rainy","temperature":12.4,"precipitation_probability":70},
            {"datetime":"2026-12-09T05:00:00+00:00","condition":"cloudy","temperature":8},
            {"datetime":"2026-12-09T06:00:00+00:00","condition":"fog","temperature":7}
            ]"""
        )
        val now = ZonedDateTime.of(2026, 12, 8, 14, 30, 0, 0, zone) // 13:00 and earlier have passed
        val h = WeatherBuilder.hourly(daily, hourly, zone, now)
        assertEquals(
            listOf(
                Hourly(0, 0, listOf(WeatherHour(15, "Rain", 12, 70), WeatherHour(23, "Cloudy", 8))),
                Hourly(0, 1, listOf(WeatherHour(0, "Fog", 7))),
                Hourly(0, 2, emptyList())
            ),
            h
        )
        assertEquals(emptyList<Hourly>(), WeatherBuilder.hourly(null, hourly, zone, now))
    }

    @Test
    fun fahrenheitNoForecastAndUnavailable() {
        val f = WeatherBuilder.build(
            entity("sunny", """{"temperature":70.5,"temperature_unit":"°F"}"""),
            null,
            zone,
            today
        )
        assertEquals(Weather(0, "Sunny", temp = 71, unit = "F"), f)
        val off = WeatherBuilder.build(entity("unavailable", "{}"), null, zone, today)
        assertEquals(Weather(0, "No data", temp = null, unit = "C"), off)
    }

    @Test
    fun everyConditionFitsTheWatch() {
        val all = listOf(
            "clear-night", "cloudy", "exceptional", "fog", "hail", "lightning", "lightning-rainy", "partlycloudy",
            "pouring", "rainy", "snowy", "snowy-rainy", "sunny", "windy", "windy-variant"
        )
        for (c in all) {
            val text = WeatherBuilder.conditionText(c)
            assertTrue("$c -> $text", text.length <= 14 && text.all { it.code in 32..126 })
        }
    }
}
