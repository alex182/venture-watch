package com.venturewatch.companion.steps

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StepsReportTest {
    private fun hours(vararg pairs: Pair<Int, Int>) = List(24) { h -> pairs.firstOrNull { it.first == h }?.second ?: 0 }

    @Test
    fun mergeKeepsTheLargerCountPerHour() {
        val phone = hours(8 to 500, 9 to 300)
        // The watch lost its memory at 9 and counted again from 0.
        val watch = hours(9 to 40, 10 to 200)
        assertEquals(hours(8 to 500, 9 to 300, 10 to 200), StepsReport.merge(phone, watch))
        assertEquals(watch, StepsReport.merge(null, watch))
    }

    @Test
    fun weeksStartOnTheLocalesFirstDay() {
        val today = LocalDate.of(2026, 12, 9) // a Wednesday
        val days = mapOf(
            LocalDate.of(2026, 12, 9) to hours(9 to 1_000),
            LocalDate.of(2026, 12, 7) to hours(9 to 2_000), // Monday
            LocalDate.of(2026, 12, 6) to hours(9 to 4_000), // Sunday
            LocalDate.of(2026, 11, 20) to hours(9 to 8_000),
            LocalDate.of(2026, 12, 10) to hours(9 to 9_999) // the future (watch clock): ignored
        )
        val monday = StepsReport.weeks(days, today, DayOfWeek.MONDAY)
        assertEquals(
            listOf(LocalDate.of(2026, 12, 7), LocalDate.of(2026, 11, 30), LocalDate.of(2026, 11, 16)),
            monday.map { it.start }
        )
        assertEquals(listOf(3_000, 4_000, 8_000), monday.map { it.total })
        assertEquals(listOf(LocalDate.of(2026, 12, 9), LocalDate.of(2026, 12, 7)), monday[0].days.map { it.date })
        val sunday = StepsReport.weeks(days, today, DayOfWeek.SUNDAY)
        assertEquals(LocalDate.of(2026, 12, 6), sunday[0].start)
        assertEquals(7_000, sunday[0].total)
        // No steps at all: still this week, empty.
        assertEquals(
            listOf(WeekSteps(LocalDate.of(2026, 12, 7), 0, emptyList())),
            StepsReport.weeks(emptyMap(), today, DayOfWeek.MONDAY)
        )
    }

    @Test
    fun nextReminder() {
        val zone = ZoneId.of("America/New_York")
        val at = { d: Int, h: Int, m: Int -> ZonedDateTime.of(2026, 12, d, h, m, 0, 0, zone) }
        val hours = setOf(12, 18)
        assertEquals(at(9, 12, 0), StepsReport.nextReminder(at(9, 8, 30), hours))
        assertEquals(at(9, 18, 0), StepsReport.nextReminder(at(9, 12, 0), hours)) // not the one now
        assertEquals(at(10, 12, 0), StepsReport.nextReminder(at(9, 19, 0), hours))
        assertNull(StepsReport.nextReminder(at(9, 8, 0), emptySet()))
    }

    @Test
    fun reminderText() {
        assertEquals(
            "6,240 steps" to "3,760 to go to your goal of 10,000.",
            StepsReport.reminder(6_240, 10_000, Locale.US)
        )
        assertEquals(
            "Goal reached" to "10,412 steps today. Your goal is 10,000.",
            StepsReport.reminder(10_412, 10_000, Locale.US)
        )
    }
}
