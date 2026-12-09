package com.venturewatch.companion

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.venturewatch.companion.bridge.BridgePermissions
import com.venturewatch.companion.bridge.BridgeService
import com.venturewatch.companion.ui.VentureApp
import com.venturewatch.companion.ui.theme.VentureTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val bridgePermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (BridgePermissions.canStart(this)) BridgeService.start(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Always dark: light status/navigation bar icons on a dark background.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        setContent { VentureTheme { VentureApp() } }
        if (savedInstanceState == null) startBridgeIfWanted()
    }

    /**
     * "Keep the watch connected" is on by default: start the bridge when the app opens,
     * asking first for the permissions it needs if they're missing. Off once the user
     * stops it (Home switch or the notification's Stop).
     */
    private fun startBridgeIfWanted() {
        val container = (application as VentureApplication).container
        lifecycleScope.launch {
            if (!container.bridgeSettings.keepConnected.first() || container.bridgeStatus.running.value) return@launch
            val missing = BridgePermissions.missing(this@MainActivity)
            if (missing.isEmpty()) {
                BridgeService.start(
                    this@MainActivity
                )
            } else {
                bridgePermissions.launch(missing.toTypedArray())
            }
        }
    }

    // Keeps Home Assistant connected while the app is on screen (connectionWanted).
    override fun onStart() {
        super.onStart()
        (application as VentureApplication).container.uiVisible.value = true
    }

    override fun onStop() {
        (application as VentureApplication).container.uiVisible.value = false
        super.onStop()
    }
}
