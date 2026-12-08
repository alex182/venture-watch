package com.venturewatch.companion.weather

import com.venturewatch.ha.EntityState
import com.venturewatch.protocol.Weather
import com.venturewatch.protocol.WeatherDay
import java.time.LocalDate
import java.time.ZoneId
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
                    WeatherDay("Thu", "Sleet", 2, -3)
                )
            ),
            w
        )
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
