package com.venturewatch.companion.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.venturewatch.companion.R
import com.venturewatch.companion.steps.StepsReport
import com.venturewatch.companion.ui.components.BodyText
import com.venturewatch.companion.ui.components.SwitchRow
import com.venturewatch.companion.ui.theme.MinTouchTarget
import java.text.NumberFormat

/** Settings → Steps: the daily goal, and the hours the watch says how many steps are left. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StepsSettingsSection(
    goal: Int,
    onGoalChange: (Int) -> Unit,
    remindersOn: Boolean,
    onRemindersOnChange: (Boolean) -> Unit,
    reminderHours: Set<Int>,
    onToggleHour: (Int) -> Unit
) {
    Text(
        stringResource(R.string.settings_section_steps),
        style = MaterialTheme.typography.titleLarge,
        modifier = Modifier.semantics { heading() }
    )
    Text(stringResource(R.string.settings_steps_goal_label), style = MaterialTheme.typography.titleMedium)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        FilledTonalIconButton(
            onClick = { onGoalChange(goal - StepsReport.GOAL_STEP) },
            enabled = goal > StepsReport.GOAL_RANGE.first,
            modifier = Modifier.size(MinTouchTarget)
        ) {
            Icon(Icons.Filled.Remove, contentDescription = stringResource(R.string.settings_steps_goal_less))
        }
        Text(
            NumberFormat.getIntegerInstance().format(goal),
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
        )
        FilledTonalIconButton(
            onClick = { onGoalChange(goal + StepsReport.GOAL_STEP) },
            enabled = goal < StepsReport.GOAL_RANGE.last,
            modifier = Modifier.size(MinTouchTarget)
        ) {
            Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.settings_steps_goal_more))
        }
    }
    SwitchRow(
        title = stringResource(R.string.settings_steps_reminders_label),
        detail = stringResource(R.string.settings_steps_reminders_detail),
        checked = remindersOn,
        onCheckedChange = onRemindersOnChange
    )
    if (remindersOn) {
        BodyText(stringResource(R.string.settings_steps_hours_label))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (h in StepsReport.REMINDER_HOURS) {
                FilterChip(
                    selected = h in reminderHours,
                    onClick = { onToggleHour(h) },
                    label = { Text("%02d:00".format(h), style = MaterialTheme.typography.bodyLarge) },
                    modifier = Modifier.heightIn(min = 48.dp)
                )
            }
        }
    }
}
