package com.venturewatch.companion.steps

import java.text.NumberFormat
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters
import java.util.Locale

/** One day's steps by hour (24 counts). */
typealias StepHours = List<Int>

data class DaySteps(val date: LocalDate, val total: Int)

/** A week from [start] (the locale's first day of the week), its [days] newest first. */
data class WeekSteps(val start: LocalDate, val total: Int, val days: List<DaySteps>)

/** Steps arithmetic for the Steps screens and the reminders; no Android in here. */
object StepsReport {
    const val DEFAULT_GOAL = 10_000
    const val GOAL_STEP = 500
    val GOAL_RANGE = 1_000..50_000

    /** Hours a reminder can be set for, and the ones set until the user changes them. */
    val REMINDER_HOURS = 7..22
    val DEFAULT_REMINDER_HOURS = setOf(12, 15, 18, 21)

    /**
     * What the watch sent for a day, merged with what the phone has: counts only grow, so each
     * hour keeps the larger. A watch that lost its memory then can't wipe out earlier hours.
     */
    fun merge(old: StepHours?, new: StepHours): StepHours =
        if (old == null || old.size != 24) new else List(24) { maxOf(old[it], new[it]) }

    /** Weeks with steps, newest first, the current one always included, at most [maxWeeks]. */
    fun weeks(
        days: Map<LocalDate, StepHours>,
        today: LocalDate,
        firstDay: DayOfWeek,
        maxWeeks: Int = 12
    ): List<WeekSteps> {
        val byWeek = days.filterKeys { !it.isAfter(today) }
            .map { (date, hours) -> DaySteps(date, hours.sum()) }
            .groupBy { weekStart(it.date, firstDay) }
            .toMutableMap()
        byWeek.putIfAbsent(weekStart(today, firstDay), emptyList())
        return byWeek.entries
            .sortedByDescending { it.key }
            .take(maxWeeks)
            .map { (start, list) -> WeekSteps(start, list.sumOf { it.total }, list.sortedByDescending { it.date }) }
    }

    fun weekStart(date: LocalDate, firstDay: DayOfWeek): LocalDate =
        date.with(TemporalAdjusters.previousOrSame(firstDay))

    /** The next reminder after [now] at one of [hours] (on the hour), or null for none. */
    fun nextReminder(now: ZonedDateTime, hours: Set<Int>): ZonedDateTime? {
        if (hours.isEmpty()) return null
        val todayStart = now.toLocalDate().atStartOfDay(now.zone)
        for (dayOffset in 0L..1L) {
            val day = todayStart.plusDays(dayOffset)
            for (h in hours.sorted()) {
                val at = day.toLocalDate().atTime(h, 0).atZone(now.zone)
                if (at.isAfter(now)) return at
            }
        }
        return null
    }

    /** The reminder on the watch: (title, text). */
    fun reminder(today: Int, goal: Int, locale: Locale = Locale.getDefault()): Pair<String, String> {
        val nf = NumberFormat.getIntegerInstance(locale)
        return if (today >= goal) {
            "Goal reached" to "${nf.format(today)} steps today. Your goal is ${nf.format(goal)}."
        } else {
            "${nf.format(today)} steps" to "${nf.format(goal - today)} to go to your goal of ${nf.format(goal)}."
        }
    }
}
