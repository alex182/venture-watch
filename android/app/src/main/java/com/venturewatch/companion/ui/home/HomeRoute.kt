package com.venturewatch.companion.ui.home

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.venturewatch.companion.AppContainer
import com.venturewatch.companion.bridge.BridgePermissions
import com.venturewatch.companion.bridge.BridgeService
import com.venturewatch.companion.data.TransportKind
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** Everything the Home tab shows, from the app's own state. */
fun homeState(container: AppContainer): Flow<HomeUiState> {
    val connections = combine(
        container.haClient.state,
        container.settingsRepository.settings,
        container.watchManager.state,
        container.watchManager.kind,
        container.watchManager.savedWatch
    ) { ha, settings, watch, kind, saved ->
        HomeUiState(
            ha = ha,
            haConfigured = settings.baseUrl.isNotBlank() && settings.hasToken,
            watch = watch,
            watchChosen = kind == TransportKind.Virtual || saved != null
        )
    }
    val withBridge = combine(
        connections,
        container.bridgeStatus.running,
        container.bridgeSettings.startOnBoot,
        container.bridgeStatus.lastNotification,
        container.bridgeStatus.lastCommand
    ) { s, running, boot, notification, command ->
        s.copy(bridgeRunning = running, startOnBoot = boot, lastNotification = notification, lastCommand = command)
    }
    return combine(withBridge, container.phoneFinder.ringing) { s, ringing -> s.copy(findRinging = ringing) }
}

/** The Home tab with its Android plumbing: permissions, battery optimization, the service. */
@Composable
fun HomeRoute(container: AppContainer, onOpenSettings: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by remember { homeState(container) }.collectAsStateWithLifecycle(HomeUiState())
    var permissionDenied by remember { mutableStateOf(false) }
    var system by remember { mutableStateOf(HomeSystemState()) }

    fun refresh() {
        system = HomeSystemState(
            permissionDenied = permissionDenied,
            localNetworkMissing = !BridgePermissions.hasLocalNetwork(context),
            batteryExempt = BridgePermissions.isBatteryExempt(context)
        )
    }
    LifecycleResumeEffect(Unit) {
        refresh()
        onPauseOrDispose {}
    }

    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        permissionDenied = !BridgePermissions.canStart(context)
        if (!permissionDenied) BridgeService.start(context)
        refresh()
    }
    val localNetwork = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { refresh() }

    HomeScreen(
        state = state,
        system = system,
        actions = HomeActions(
            setBridge = { on ->
                scope.launch { container.bridgeSettings.setKeepConnected(on) }
                if (!on) {
                    BridgeService.stop(context)
                } else {
                    val missing = BridgePermissions.missing(context)
                    if (missing.isEmpty()) BridgeService.start(context) else permissions.launch(missing.toTypedArray())
                }
            },
            setStartOnBoot = { on -> scope.launch { container.bridgeSettings.setStartOnBoot(on) } },
            allowLocalNetwork = {
                if (Build.VERSION.SDK_INT >= BridgePermissions.SDK_LOCAL_NETWORK) {
                    localNetwork.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
                }
            },
            allowBackground = { requestBatteryExemption(context) },
            openAppSettings = {
                context.startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null)
                    )
                )
            },
            openSettings = onOpenSettings,
            stopFindPhone = { container.phoneFinder.stop("app") }
        )
    )
}

// A watch companion that must stay connected is an accepted use of this direct request.
@SuppressLint("BatteryLife")
private fun requestBatteryExemption(context: android.content.Context) {
    val direct =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:${context.packageName}".toUri())
    try {
        context.startActivity(direct)
    } catch (e: ActivityNotFoundException) {
        context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    }
}
