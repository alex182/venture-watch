package com.venturewatch.companion.ui.screens

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.NotificationsNone
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material.icons.outlined.WatchOff
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.venturewatch.companion.R
import com.venturewatch.companion.ui.components.BigButton
import com.venturewatch.companion.ui.components.BodyText
import com.venturewatch.companion.ui.components.ScreenColumn
import com.venturewatch.companion.ui.components.StatusCard
import com.venturewatch.companion.ui.components.StatusTone

// Placeholder screens for T4. Later tickets fill them in, keeping the same
// accessible building blocks (ScreenColumn, StatusCard, BigButton).

@Composable
fun HomeScreen(onOpenSettings: () -> Unit) {
    ScreenColumn(title = stringResource(R.string.nav_home)) {
        StatusCard(
            label = stringResource(R.string.status_ha),
            value = stringResource(R.string.status_not_connected),
            icon = Icons.Outlined.CloudOff,
            tone = StatusTone.Warning
        )
        StatusCard(
            label = stringResource(R.string.status_watch),
            value = stringResource(R.string.status_not_connected),
            icon = Icons.Outlined.WatchOff,
            tone = StatusTone.Warning
        )
        StatusCard(
            label = stringResource(R.string.status_last_notification),
            value = stringResource(R.string.status_none_yet),
            icon = Icons.Outlined.NotificationsNone,
            tone = StatusTone.Neutral
        )
        StatusCard(
            label = stringResource(R.string.status_last_command),
            value = stringResource(R.string.status_none_yet),
            icon = Icons.Outlined.TouchApp,
            tone = StatusTone.Neutral
        )
        BodyText(stringResource(R.string.home_intro))
        BigButton(stringResource(R.string.open_settings), onOpenSettings, icon = Icons.Outlined.Settings)
    }
}

@Composable
fun LightsScreen(onOpenSettings: () -> Unit) {
    ScreenColumn(title = stringResource(R.string.nav_lights)) {
        BodyText(stringResource(R.string.lights_empty))
        BigButton(stringResource(R.string.open_settings), onOpenSettings, icon = Icons.Outlined.Settings)
    }
}

@Composable
fun WatchScreen() {
    ScreenColumn(title = stringResource(R.string.nav_watch)) {
        StatusCard(
            label = stringResource(R.string.status_watch),
            value = stringResource(R.string.watch_empty),
            icon = Icons.Outlined.WatchOff,
            tone = StatusTone.Warning
        )
    }
}

@Composable
fun LogScreen() {
    ScreenColumn(title = stringResource(R.string.nav_log)) {
        StatusCard(
            label = stringResource(R.string.log_recent),
            value = stringResource(R.string.log_empty),
            icon = Icons.Outlined.History,
            tone = StatusTone.Neutral
        )
    }
}

@Composable
fun SettingsScreen() {
    ScreenColumn(title = stringResource(R.string.nav_settings)) {
        BodyText(stringResource(R.string.settings_placeholder))
    }
}
