package com.venturewatch.companion.ui.watch

import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.venturewatch.companion.AppContainer
import com.venturewatch.companion.BuildConfig

/** The Watch tab with its Android plumbing: permissions, Bluetooth on/off, scanning. */
@Composable
fun WatchRoute(container: AppContainer, onOpenVirtualWatch: () -> Unit) {
    val context = LocalContext.current
    val vm: WatchViewModel = viewModel { WatchViewModel(container.watchManager, container.bleScanner::scan) }
    val wm = vm.manager
    val link by wm.state.collectAsStateWithLifecycle()
    val kind by wm.kind.collectAsStateWithLifecycle()
    val saved by wm.savedWatch.collectAsStateWithLifecycle()
    val scan by vm.scanUi.collectAsStateWithLifecycle()
    val testResult by vm.testResult.collectAsStateWithLifecycle()

    var granted by rememberSaveable { mutableStateOf(hasBlePermissions(context)) }
    var denied by rememberSaveable { mutableStateOf(false) }
    var bluetoothOn by rememberSaveable { mutableStateOf(container.bleScanner.isEnabled) }
    // Settings may change while the app is in the background.
    LifecycleResumeEffect(Unit) {
        granted = hasBlePermissions(context)
        bluetoothOn = container.bleScanner.isEnabled
        onPauseOrDispose { vm.stopScan() }
    }
    val permissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            granted = result.values.all { it }
            denied = !granted
        }
    val enableLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        bluetoothOn = container.bleScanner.isEnabled
    }

    WatchContent(
        link = link,
        kind = kind,
        showDebug = BuildConfig.DEBUG,
        ble = BleUi(
            available = container.bleScanner.isAvailable,
            permissionGranted = granted,
            permissionDenied = denied,
            bluetoothOn = bluetoothOn,
            saved = saved
        ),
        scan = scan,
        testResult = testResult,
        actions = WatchActions(
            connect = wm::connect,
            disconnect = wm::disconnect,
            selectKind = wm::select,
            openVirtualWatch = onOpenVirtualWatch,
            requestPermission = { permissionLauncher.launch(blePermissions()) },
            openAppSettings = {
                context.startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null)
                    )
                )
            },
            turnOnBluetooth = { enableLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) },
            startScan = vm::startScan,
            stopScan = vm::stopScan,
            connectTo = vm::connectTo,
            forget = wm::forget,
            sendTestNotification = { vm.sendTest(container.watchSync::sendTestNotification) }
        )
    )
}
