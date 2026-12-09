package com.venturewatch.companion.ui.steps

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.venturewatch.companion.AppContainer
import com.venturewatch.companion.R
import com.venturewatch.companion.steps.StepHours
import com.venturewatch.companion.steps.StepsReport
import com.venturewatch.companion.ui.components.BodyText
import com.venturewatch.companion.ui.components.ScreenColumn
import com.venturewatch.companion.ui.components.highVisibilityFocus
import com.venturewatch.companion.ui.theme.MinTouchTarget
import com.venturewatch.companion.ui.theme.VentureColors
import java.text.NumberFormat
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.temporal.WeekFields

private val numbers: NumberFormat get() = NumberFormat.getIntegerInstance()
private fun Int.grouped(): String = numbers.format(this)

/** Steps tab: today against the goal, then each week's total and its days. Tap a day for its hours. */
@Composable
fun StepsRoute(container: AppContainer, onOpenDay: (LocalDate) -> Unit) {
    val days by container.stepsStore.days.collectAsStateWithLifecycle()
    val goal by container.stepsSettings.goal.collectAsStateWithLifecycle(StepsReport.DEFAULT_GOAL)
    StepsScreen(days, goal, LocalDate.now(), onOpenDay)
}

@Composable
fun StepsScreen(days: Map<LocalDate, StepHours>, goal: Int, today: LocalDate, onOpenDay: (LocalDate) -> Unit) {
    ScreenColumn(title = stringResource(R.string.nav_steps)) {
        val todayTotal = days[today]?.sum() ?: 0
        TodayCard(todayTotal, goal, onClick = { onOpenDay(today) })
        val locale = LocalConfiguration.current.locales[0]
        val weeks = StepsReport.weeks(days, today, WeekFields.of(locale).firstDayOfWeek)
        if (days.isEmpty()) BodyText(stringResource(R.string.steps_none_yet))
        val dayFormat = DateTimeFormatter.ofPattern("EEE, MMM d")
        val weekFormat = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
        for ((i, week) in weeks.withIndex()) {
            Column(Modifier.fillMaxWidth()) {
                val label = if (i == 0) {
                    stringResource(R.string.steps_this_week)
                } else {
                    stringResource(R.string.steps_week_of, week.start.format(weekFormat))
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics(mergeDescendants = true) { heading() }
                ) {
                    Text(label, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    Text(
                        stringResource(R.string.steps_count, week.total.grouped()),
                        style = MaterialTheme.typography.titleMedium
                    )
                }
                for (d in week.days) {
                    HorizontalDivider(color = VentureColors.SurfaceRaised)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = MinTouchTarget)
                            .highVisibilityFocus()
                            .clickable(role = Role.Button) { onOpenDay(d.date) }
                            .padding(vertical = 4.dp)
                    ) {
                        Text(
                            if (d.date == today) stringResource(R.string.steps_today) else d.date.format(dayFormat),
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            d.total.grouped(),
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (d.total >= goal) VentureColors.Good else VentureColors.OnBackground
                        )
                        if (d.total >= goal) {
                            Text(
                                " ✓",
                                style = MaterialTheme.typography.bodyLarge,
                                color = VentureColors.Good,
                                modifier = Modifier.semantics { contentDescription = "goal reached" }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TodayCard(today: Int, goal: Int, onClick: () -> Unit) {
    val left = goal - today
    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            .background(VentureColors.Surface, RoundedCornerShape(16.dp))
            .highVisibilityFocus(cornerRadius = 16.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(20.dp)
            .semantics(mergeDescendants = true) {}
    ) {
        Text(stringResource(R.string.steps_today), style = MaterialTheme.typography.titleMedium)
        Text(today.grouped(), style = MaterialTheme.typography.displayMedium)
        LinearProgressIndicator(
            progress = { (today.toFloat() / goal).coerceIn(0f, 1f) },
            color = if (left <= 0) VentureColors.Good else VentureColors.Primary,
            trackColor = VentureColors.SurfaceRaised,
            modifier = Modifier
                .fillMaxWidth()
                .height(10.dp)
        )
        Text(
            if (left <= 0) {
                stringResource(R.string.steps_goal_reached, goal.grouped())
            } else {
                stringResource(R.string.steps_to_go, left.grouped(), goal.grouped())
            },
            style = MaterialTheme.typography.bodyLarge,
            color = VentureColors.OnSurfaceVariant
        )
    }
}

/** One day: its total and a bar per hour, then the hours with steps as a list. */
@Composable
fun StepsDayRoute(container: AppContainer, date: LocalDate) {
    val days by container.stepsStore.days.collectAsStateWithLifecycle()
    val goal by container.stepsSettings.goal.collectAsStateWithLifecycle(StepsReport.DEFAULT_GOAL)
    StepsDayScreen(date, days[date] ?: List(24) { 0 }, goal)
}

@Composable
fun StepsDayScreen(date: LocalDate, hours: StepHours, goal: Int) {
    ScreenColumn(title = date.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL))) {
        val total = hours.sum()
        Text(stringResource(R.string.steps_count, total.grouped()), style = MaterialTheme.typography.displaySmall)
        Text(
            if (total >= goal) {
                stringResource(R.string.steps_goal_reached, goal.grouped())
            } else {
                stringResource(R.string.steps_to_go, (goal - total).grouped(), goal.grouped())
            },
            style = MaterialTheme.typography.bodyLarge,
            color = VentureColors.OnSurfaceVariant
        )
        HourChart(hours)
        Text(
            stringResource(R.string.steps_by_hour),
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.semantics { heading() }
        )
        val active = hours.withIndex().filter { it.value > 0 }
        if (active.isEmpty()) BodyText(stringResource(R.string.steps_no_steps_day))
        for ((h, n) in active) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
                    .semantics(mergeDescendants = true) {}
            ) {
                Text(
                    "%02d:00–%02d:00".format(h, (h + 1) % 24),
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.weight(1f)
                )
                Text(n.grouped(), style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

/** 24 bars, midnight to midnight, the busiest hour full height. */
@Composable
private fun HourChart(hours: StepHours) {
    val most = hours.maxOrNull()?.coerceAtLeast(1) ?: 1
    val busiest = hours.indexOf(hours.maxOrNull() ?: 0)
    val summary = stringResource(R.string.steps_chart_description, busiest, most.grouped())
    Column(Modifier.fillMaxWidth()) {
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(160.dp)
                .semantics { contentDescription = summary }
        ) {
            val slot = size.width / 24f
            val barW = slot * 0.7f
            for ((h, n) in hours.withIndex()) {
                if (n <= 0) continue
                val barH = size.height * n / most
                drawRect(
                    color = VentureColors.Primary,
                    topLeft = Offset(h * slot + (slot - barW) / 2, size.height - barH),
                    size = Size(barW, barH)
                )
            }
            drawLine(VentureColors.Outline, Offset(0f, size.height), Offset(size.width, size.height), strokeWidth = 2f)
        }
        Row(Modifier.fillMaxWidth()) {
            for (label in listOf("0", "6", "12", "18")) {
                Text(
                    label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = VentureColors.OnSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}
