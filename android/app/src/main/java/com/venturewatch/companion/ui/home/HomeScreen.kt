package com.venturewatch.companion.ui.home

import android.text.format.DateFormat
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BatteryAlert
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Lan
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.NotificationsNone
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material.icons.outlined.Watch
import androidx.compose.material.icons.outlined.WatchOff
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import com.venturewatch.companion.R
import com.venturewatch.companion.bridge.LastCommand
import com.venturewatch.companion.bridge.LastNotification
import com.venturewatch.companion.ui.StatusText
import com.venturewatch.companion.ui.components.BigButton
import com.venturewatch.companion.ui.components.BodyText
import com.venturewatch.companion.ui.components.ScreenColumn
import com.venturewatch.companion.ui.components.StatusCard
import com.venturewatch.companion.ui.components.StatusTone
import com.venturewatch.companion.ui.components.SwitchRow
import com.venturewatch.ha.HaConnectionState
import com.venturewatch.protocol.Ack
import com.venturewatch.transport.WatchLinkState
import java.util.Date

data class HomeUiState(
    val ha: HaConnectionState = HaConnectionState.Disconnected,
    val haConfigured: Boolean = false,
    val watch: WatchLinkState = WatchLinkState.Disconnected,
    val watchChosen: Boolean = false,
    val bridgeRunning: Boolean = false,
    val startOnBoot: Boolean = false,
    val lastNotification: LastNotification? = null,
    val lastCommand: LastCommand? = null,
    /** Find my phone is ringing. */
    val findRinging: Boolean = false
)

/** Things only Android can tell (permissions, battery optimization); refreshed on resume. */
data class HomeSystemState(
    val permissionDenied: Boolean = false,
    val localNetworkMissing: Boolean = false,
    val batteryExempt: Boolean = true
)

class HomeActions(
    val setBridge: (Boolean) -> Unit = {},
    val setStartOnBoot: (Boolean) -> Unit = {},
    val allowLocalNetwork: () -> Unit = {},
    val allowBackground: () -> Unit = {},
    val openAppSettings: () -> Unit = {},
    val openSettings: () -> Unit = {},
    val stopFindPhone: () -> Unit = {}
)

@Composable
fun HomeScreen(state: HomeUiState, system: HomeSystemState, actions: HomeActions) {
    val res = LocalResources.current
    ScreenColumn(title = stringResource(R.string.nav_home)) {
        if (state.findRinging) {
            StatusCard(
                label = stringResource(R.string.home_find_label),
                value = stringResource(R.string.home_find_ringing),
                icon = Icons.Outlined.NotificationsActive,
                tone = StatusTone.Warning
            )
            BigButton(stringResource(R.string.home_find_stop), actions.stopFindPhone)
        }
        SwitchRow(
            title = stringResource(R.string.home_bridge_label),
            detail = stringResource(if (state.bridgeRunning) R.string.home_bridge_on else R.string.home_bridge_off),
            checked = state.bridgeRunning,
            onCheckedChange = actions.setBridge
        )
        if (system.permissionDenied && !state.bridgeRunning) {
            StatusCard(
                label = stringResource(R.string.home_permission_label),
                value = stringResource(R.string.home_permission_denied),
                icon = Icons.Outlined.WarningAmber,
                tone = StatusTone.Warning
            )
            BigButton(stringResource(R.string.ble_open_app_settings), actions.openAppSettings)
        }
        if (state.bridgeRunning && !system.batteryExempt) {
            StatusCard(
                label = stringResource(R.string.home_battery_label),
                value = stringResource(R.string.home_battery_explain),
                icon = Icons.Outlined.BatteryAlert,
                tone = StatusTone.Warning
            )
            BigButton(stringResource(R.string.home_battery_allow), actions.allowBackground)
        }
        if (state.haConfigured && system.localNetworkMissing) {
            StatusCard(
                label = stringResource(R.string.home_local_network_label),
                value = stringResource(R.string.home_local_network_missing),
                icon = Icons.Outlined.Lan,
                tone = StatusTone.Warning
            )
            BigButton(stringResource(R.string.home_local_network_allow), actions.allowLocalNetwork)
        }

        val haOk = state.ha == HaConnectionState.Connected
        StatusCard(
            label = stringResource(R.string.status_ha),
            value = StatusText.ha(res, state.ha, state.haConfigured),
            icon = if (haOk) Icons.Outlined.Cloud else Icons.Outlined.CloudOff,
            tone = if (haOk) StatusTone.Good else StatusTone.Warning
        )
        val watchOk = state.watch is WatchLinkState.Connected
        StatusCard(
            label = stringResource(R.string.status_watch),
            value = StatusText.watch(res, state.watch, state.watchChosen),
            icon = if (watchOk) Icons.Outlined.Watch else Icons.Outlined.WatchOff,
            tone = if (watchOk) StatusTone.Good else StatusTone.Warning
        )
        StatusCard(
            label = stringResource(R.string.status_last_notification),
            value = state.lastNotification?.let {
                stringResource(R.string.home_last_notification, it.title, timeOf(it.atMs))
            } ?: stringResource(R.string.status_none_yet),
            icon = Icons.Outlined.NotificationsNone,
            tone = StatusTone.Neutral
        )
        StatusCard(
            label = stringResource(R.string.status_last_command),
            value = state.lastCommand?.let { commandText(it) } ?: stringResource(R.string.status_none_yet),
            icon = Icons.Outlined.TouchApp,
            tone = if (state.lastCommand?.ok == false) StatusTone.Warning else StatusTone.Neutral
        )

        SwitchRow(
            title = stringResource(R.string.home_boot_label),
            detail = stringResource(R.string.home_boot_detail),
            checked = state.startOnBoot,
            onCheckedChange = actions.setStartOnBoot
        )
        if (!state.haConfigured) {
            BodyText(stringResource(R.string.home_intro))
            BigButton(stringResource(R.string.open_settings), actions.openSettings, icon = Icons.Outlined.Settings)
        }
    }
}

@Composable
private fun timeOf(ms: Long): String = DateFormat.getTimeFormat(LocalContext.current).format(Date(ms))

@Composable
private fun commandText(c: LastCommand): String {
    val op = stringResource(if (c.op == "Set") R.string.home_command_set else R.string.home_command_toggle)
    val result = when {
        c.ok -> stringResource(R.string.home_command_done)
        c.error == Ack.ERR_BUSY -> stringResource(R.string.home_command_busy)
        else -> stringResource(R.string.home_command_failed, c.error ?: "?")
    }
    return stringResource(R.string.home_last_command, op, c.target, timeOf(c.atMs), result)
}
