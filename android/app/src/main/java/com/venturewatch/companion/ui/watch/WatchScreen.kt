package com.venturewatch.companion.ui.watch

import android.os.Build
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
import androidx.compose.material.icons.automirrored.outlined.BluetoothSearching
import androidx.compose.material.icons.outlined.Bluetooth
import androidx.compose.material.icons.outlined.BluetoothDisabled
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.venturewatch.companion.R
import com.venturewatch.companion.data.SavedWatch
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
import com.venturewatch.transport.ble.ScanHit

data class BleUi(
    val available: Boolean = true,
    val permissionGranted: Boolean = false,
    /** Asked and refused: point to the app's settings as well. */
    val permissionDenied: Boolean = false,
    val bluetoothOn: Boolean = true,
    val saved: SavedWatch? = null
)

class WatchActions(
    val connect: () -> Unit = {},
    val disconnect: () -> Unit = {},
    val selectKind: (TransportKind) -> Unit = {},
    val openVirtualWatch: () -> Unit = {},
    val requestPermission: () -> Unit = {},
    val openAppSettings: () -> Unit = {},
    val turnOnBluetooth: () -> Unit = {},
    val startScan: () -> Unit = {},
    val stopScan: () -> Unit = {},
    val connectTo: (ScanHit) -> Unit = {},
    val forget: () -> Unit = {},
    val sendTestNotification: () -> Unit = {}
)

@Composable
fun WatchContent(
    link: WatchLinkState,
    kind: TransportKind,
    showDebug: Boolean,
    actions: WatchActions,
    ble: BleUi = BleUi(),
    scan: ScanUi = ScanUi(),
    testResult: String? = null
) {
    ScreenColumn(title = stringResource(R.string.nav_watch)) {
        LinkStatus(link)
        val busy =
            link is WatchLinkState.Connected || link == WatchLinkState.Connecting || link == WatchLinkState.Scanning ||
                link == WatchLinkState.Pairing
        val canConnect = kind == TransportKind.Virtual || ble.saved != null
        if (busy) {
            SecondaryButton(stringResource(R.string.watch_disconnect), actions.disconnect)
        } else if (canConnect && (kind == TransportKind.Virtual || ble.permissionGranted)) {
            BigButton(stringResource(R.string.watch_connect), actions.connect, icon = Icons.Outlined.Link)
        }

        if (kind == TransportKind.Bluetooth) BluetoothSection(ble, scan, link, actions)

        if (showDebug) {
            Heading(stringResource(R.string.watch_debug_section))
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
            if (link is WatchLinkState.Connected) {
                SecondaryButton(stringResource(R.string.watch_send_test), actions.sendTestNotification)
                testResult?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.semantics {
                            liveRegion =
                                LiveRegionMode.Polite
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun LinkStatus(link: WatchLinkState) {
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

        WatchLinkState.Pairing -> Triple(
            stringResource(R.string.watch_state_pairing),
            StatusTone.Warning,
            Icons.Outlined.Bluetooth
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
}

@Composable
private fun BluetoothSection(ble: BleUi, scan: ScanUi, link: WatchLinkState, actions: WatchActions) {
    if (ble.saved != null) {
        Heading(stringResource(R.string.ble_section))
        BodyText(
            stringResource(
                R.string.ble_saved,
                ble.saved.name ?: stringResource(R.string.ble_unnamed),
                ble.saved.address
            )
        )
        SecondaryButton(stringResource(R.string.ble_forget), actions.forget)
    }
    when {
        !ble.available -> BodyText(stringResource(R.string.ble_none))

        !ble.permissionGranted -> {
            Heading(stringResource(R.string.ble_find))
            val why = if (Build.VERSION.SDK_INT >=
                Build.VERSION_CODES.S
            ) {
                R.string.ble_permission_why
            } else {
                R.string.ble_permission_why_old
            }
            BodyText(stringResource(why))
            BigButton(
                stringResource(R.string.ble_permission_allow),
                actions.requestPermission,
                icon = Icons.Outlined.Bluetooth
            )
            if (ble.permissionDenied) {
                BodyText(stringResource(R.string.ble_permission_denied))
                SecondaryButton(stringResource(R.string.ble_open_app_settings), actions.openAppSettings)
            }
        }

        !ble.bluetoothOn || scan.problem == ScanProblem.BluetoothOff -> {
            StatusCard(
                stringResource(R.string.status_watch),
                stringResource(R.string.ble_off),
                Icons.Outlined.BluetoothDisabled,
                StatusTone.Warning
            )
            BigButton(stringResource(R.string.ble_turn_on), actions.turnOnBluetooth, icon = Icons.Outlined.Bluetooth)
        }

        link !is WatchLinkState.Connected -> {
            Heading(stringResource(R.string.ble_find))
            if (scan.scanning) {
                SecondaryButton(stringResource(R.string.ble_stop_search), actions.stopScan)
                Text(
                    stringResource(R.string.ble_searching),
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                )
            } else {
                BigButton(
                    stringResource(R.string.ble_search),
                    actions.startScan,
                    icon = Icons.AutoMirrored.Outlined.BluetoothSearching
                )
            }
            scan.hits.forEach { hit -> ScanHitRow(hit, actions.connectTo) }
            if (scan.finished && scan.hits.isEmpty() && !scan.scanning) {
                Text(
                    stringResource(R.string.ble_found_none),
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                )
            }
            if (scan.problem == ScanProblem.Failed) BodyText(stringResource(R.string.ble_scan_failed))
        }
    }
}

@Composable
private fun ScanHitRow(hit: ScanHit, connectTo: (ScanHit) -> Unit) {
    val name = hit.name ?: stringResource(R.string.ble_unnamed)
    val strength = stringResource(
        when {
            hit.rssi >= -60 -> R.string.ble_signal_strong
            hit.rssi >= -80 -> R.string.ble_signal_medium
            else -> R.string.ble_signal_weak
        }
    )
    OutlinedButton(
        onClick = { connectTo(hit) },
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = MinTouchTarget)
            .highVisibilityFocus(cornerRadius = 28.dp)
    ) {
        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
            Text(stringResource(R.string.ble_connect_to, name), style = MaterialTheme.typography.labelLarge)
            Text(
                stringResource(R.string.ble_signal, strength, hit.rssi) + " · " + hit.address,
                style = MaterialTheme.typography.bodyMedium,
                color = VentureColors.OnSurfaceVariant
            )
        }
    }
}

@Composable
private fun Heading(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleLarge,
        modifier = Modifier
            .padding(top = 16.dp)
            .semantics { heading() }
    )
}

@Composable
private fun SecondaryButton(text: String, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = MinTouchTarget)
            .highVisibilityFocus(cornerRadius = 28.dp)
    ) {
        Text(text, style = MaterialTheme.typography.labelLarge)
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
