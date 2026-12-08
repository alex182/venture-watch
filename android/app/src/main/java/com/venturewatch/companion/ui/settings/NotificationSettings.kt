package com.venturewatch.companion.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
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
import com.venturewatch.companion.notify.NotifyQueue
import com.venturewatch.companion.notify.NotifyStore
import com.venturewatch.companion.ui.components.BodyText
import com.venturewatch.companion.ui.components.SwitchRow
import com.venturewatch.companion.ui.components.highVisibilityFocus
import com.venturewatch.companion.ui.theme.MinTouchTarget
import com.venturewatch.companion.ui.theme.VentureColors

/** Settings → Watch notifications (T12). */
@Composable
fun NotificationSettingsSection(
    showOnPhone: Boolean,
    ttlMinutes: Int,
    onShowOnPhoneChange: (Boolean) -> Unit,
    onTtlChange: (Int) -> Unit
) {
    Text(
        stringResource(R.string.settings_section_notify),
        style = MaterialTheme.typography.titleLarge,
        modifier = Modifier.semantics { heading() }
    )
    SwitchRow(
        title = stringResource(R.string.settings_notify_phone_label),
        detail = stringResource(R.string.settings_notify_phone_detail),
        checked = showOnPhone,
        onCheckedChange = onShowOnPhoneChange
    )
    Text(stringResource(R.string.settings_notify_ttl_label), style = MaterialTheme.typography.titleMedium)
    BodyText(stringResource(R.string.settings_notify_ttl_detail, NotifyQueue.DEFAULT_MAX))
    Column(Modifier.selectableGroup()) {
        for (minutes in NotifyStore.TTL_CHOICES) {
            val label = if (minutes % 60 == 0) {
                pluralStringResource(R.plurals.hours, minutes / 60, minutes / 60)
            } else {
                pluralStringResource(R.plurals.minutes, minutes, minutes)
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = MinTouchTarget)
                    .highVisibilityFocus()
                    .selectable(selected = minutes == ttlMinutes, role = Role.RadioButton) { onTtlChange(minutes) }
                    .padding(vertical = 4.dp)
            ) {
                RadioButton(
                    selected = minutes == ttlMinutes,
                    onClick = null,
                    colors = RadioButtonDefaults.colors(
                        selectedColor = VentureColors.Primary,
                        unselectedColor = VentureColors.OnSurfaceVariant
                    )
                )
                Text(label, style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}
