package com.venturewatch.companion

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.venturewatch.companion.ui.VentureApp
import com.venturewatch.companion.ui.theme.VentureTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        // Always dark: light status/navigation bar icons on a dark background.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        setContent { VentureTheme { VentureApp() } }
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
