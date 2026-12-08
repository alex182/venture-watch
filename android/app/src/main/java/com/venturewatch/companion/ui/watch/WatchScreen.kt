package com.venturewatch.companion.ui.watch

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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.Watch
import androidx.compose.material.icons.outlined.WatchOff
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.venturewatch.companion.R
import com.venturewatch.companion.data.TransportKind
import com.venturewatch.companion.ui.components.BigButton
import com.venturewatch.companion.ui.components.BodyText
import com.venturewatch.companion.ui.components.ScreenColumn
import com.venturewatch.companion.ui.components.StatusCard
import com.venturewatch.companion.ui.components.StatusTone
import com.venturewatch.companion.ui.components.highVisibilityFocus
import com.venturewatch.companion.ui.theme.MinTouchTarget
import com.venturewatch.companion.ui.theme.VentureColors
import com.venturewatch.transport.WatchLinkState

class WatchActions(
    val connect: () -> Unit = {},
    val disconnect: () -> Unit = {},
    val selectKind: (TransportKind) -> Unit = {},
    val openVirtualWatch: () -> Unit = {}
)

@Composable
fun WatchContent(link: WatchLinkState, kind: TransportKind, showDebug: Boolean, actions: WatchActions) {
    ScreenColumn(title = stringResource(R.string.nav_watch)) {
        val (value, tone, icon) = when (link) {
            WatchLinkState.Disconnected -> Triple(
                stringResource(R.string.watch_state_disconnected),
                StatusTone.Warning,
                Icons.Outlined.WatchOff
            )

            WatchLinkState.Scanning -> Triple(
                stringResource(R.string.watch_state_scanning),
                StatusTone.Neutral,
                Icons.Outlined.Sync
            )

            WatchLinkState.Connecting -> Triple(
                stringResource(R.string.watch_state_connecting),
                StatusTone.Neutral,
                Icons.Outlined.Sync
            )

            is WatchLinkState.Connected -> Triple(
                stringResource(R.string.watch_state_connected, link.info.name),
                StatusTone.Good,
                Icons.Outlined.Watch
            )

            is WatchLinkState.Failed -> Triple(
                stringResource(R.string.watch_state_failed, link.reason),
                StatusTone.Error,
                Icons.Outlined.ErrorOutline
            )
        }
        StatusCard(stringResource(R.string.status_watch), value, icon, tone)
        if (link is WatchLinkState.Connected) {
            val battery = link.info.battery?.let { stringResource(R.string.watch_battery_percent, it) }
                ?: stringResource(R.string.watch_unknown)
            BodyText(
                stringResource(
                    R.string.watch_info,
                    link.info.protocolVersion,
                    link.info.firmware ?: stringResource(R.string.watch_unknown),
                    battery
                )
            )
        }
        when (link) {
            is WatchLinkState.Connected, WatchLinkState.Connecting, WatchLinkState.Scanning ->
                OutlinedButton(
                    onClick = actions.disconnect,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = MinTouchTarget)
                        .highVisibilityFocus(cornerRadius = 28.dp)
                ) {
                    Text(stringResource(R.string.watch_disconnect), style = MaterialTheme.typography.labelLarge)
                }

            else -> BigButton(stringResource(R.string.watch_connect), actions.connect, icon = Icons.Outlined.Link)
        }

        if (showDebug) {
            Text(
                stringResource(R.string.watch_debug_section),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier
                    .padding(top = 16.dp)
                    .semantics { heading() }
            )
            BodyText(stringResource(R.string.watch_debug_kind))
            Column(Modifier.selectableGroup()) {
                KindRow(TransportKind.Virtual, stringResource(R.string.watch_kind_virtual), kind, actions.selectKind)
                KindRow(
                    TransportKind.Bluetooth,
                    stringResource(R.string.watch_kind_bluetooth),
                    kind,
                    actions.selectKind
                )
            }
            if (kind == TransportKind.Virtual) {
                BigButton(
                    stringResource(R.string.watch_open_virtual),
                    actions.openVirtualWatch,
                    icon = Icons.Outlined.Watch
                )
            }
        }
    }
}

@Composable
private fun KindRow(value: TransportKind, label: String, selected: TransportKind, onSelect: (TransportKind) -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = MinTouchTarget)
            .selectable(selected = value == selected, role = Role.RadioButton, onClick = { onSelect(value) })
            .highVisibilityFocus()
            .padding(horizontal = 8.dp)
    ) {
        RadioButton(
            selected = value == selected,
            onClick = null,
            colors = RadioButtonDefaults.colors(
                selectedColor = VentureColors.Primary,
                unselectedColor = VentureColors.OnSurfaceVariant
            )
        )
        Spacer(Modifier.width(12.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}
