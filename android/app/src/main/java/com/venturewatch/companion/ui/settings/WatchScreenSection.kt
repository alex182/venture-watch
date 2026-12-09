package com.venturewatch.companion.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.venturewatch.companion.R
import com.venturewatch.companion.data.WatchScreenSettings
import com.venturewatch.companion.ui.components.BodyText
import com.venturewatch.companion.ui.components.highVisibilityFocus
import com.venturewatch.companion.ui.theme.MinTouchTarget
import com.venturewatch.companion.ui.theme.VentureColors

/**
 * Settings → Watch screen lock: how long a double press shows the screen while the watch
 * is locked (a long press of its button locks and unlocks).
 */
@Composable
fun WatchScreenSection(
    wakeSeconds: Int,
    onWakeSecondsChange: (Int) -> Unit,
    autoLockSeconds: Int = WatchScreenSettings.DEFAULT_AUTO_LOCK_S,
    onAutoLockSecondsChange: (Int) -> Unit = {}
) {
    Text(
        stringResource(R.string.settings_section_watch_lock),
        style = MaterialTheme.typography.titleLarge,
        modifier = Modifier.semantics { heading() }
    )
    BodyText(stringResource(R.string.settings_watch_lock_detail))
    Text(stringResource(R.string.settings_watch_auto_lock_label), style = MaterialTheme.typography.titleMedium)
    RadioGroup(WatchScreenSettings.AUTO_LOCK_CHOICES, autoLockSeconds, onAutoLockSecondsChange) { s ->
        when {
            s == WatchScreenSettings.NEVER -> stringResource(R.string.settings_watch_auto_lock_never)
            s % 60 == 0 -> pluralStringResource(R.plurals.settings_watch_minutes, s / 60, s / 60)
            else -> pluralStringResource(R.plurals.settings_watch_wake_seconds, s, s)
        }
    }
    Text(stringResource(R.string.settings_watch_wake_label), style = MaterialTheme.typography.titleMedium)
    RadioGroup(WatchScreenSettings.CHOICES, wakeSeconds, onWakeSecondsChange) { s ->
        pluralStringResource(R.plurals.settings_watch_wake_seconds, s, s)
    }
}

@Composable
private fun RadioGroup(choices: List<Int>, selected: Int, onSelect: (Int) -> Unit, label: @Composable (Int) -> String) {
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        choices.forEach { s ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = MinTouchTarget)
                    .highVisibilityFocus(cornerRadius = 12.dp)
                    .selectable(selected = s == selected, role = Role.RadioButton, onClick = { onSelect(s) })
                    .padding(vertical = 4.dp)
            ) {
                RadioButton(
                    selected = s == selected,
                    onClick = null,
                    colors = RadioButtonDefaults.colors(
                        selectedColor = VentureColors.Focus,
                        unselectedColor = VentureColors.OnSurfaceVariant
                    )
                )
                Spacer(Modifier.width(16.dp))
                Text(label(s), style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}
