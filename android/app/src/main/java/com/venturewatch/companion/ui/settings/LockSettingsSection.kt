package com.venturewatch.companion.ui.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import com.venturewatch.companion.R
import com.venturewatch.companion.ui.components.SwitchRow

/** Settings → Locks: whether the watch may unlock doors. Locking is always allowed. */
@Composable
fun LockSettingsSection(allowWatchUnlock: Boolean, onAllowWatchUnlockChange: (Boolean) -> Unit) {
    Text(
        stringResource(R.string.settings_section_locks),
        style = MaterialTheme.typography.titleLarge,
        modifier = Modifier.semantics { heading() }
    )
    SwitchRow(
        title = stringResource(R.string.settings_locks_unlock_label),
        detail = stringResource(R.string.settings_locks_unlock_detail),
        checked = allowWatchUnlock,
        onCheckedChange = onAllowWatchUnlockChange
    )
}
