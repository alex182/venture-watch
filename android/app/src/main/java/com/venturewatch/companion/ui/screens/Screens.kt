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
// accessible building blocks (ScreenColumn, StatusCard, BigButton). Home moved to ui/home (T11).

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
