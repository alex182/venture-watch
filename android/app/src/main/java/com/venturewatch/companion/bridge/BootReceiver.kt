package com.venturewatch.companion.bridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.venturewatch.companion.VentureApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Starts the bridge when the phone starts, if the user turned that on (off by default).
 * `connectedDevice` services may be started from BOOT_COMPLETED; Android 15 blocks only
 * dataSync, camera, mediaPlayback, phoneCall, mediaProjection and microphone.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val container = (context.applicationContext as VentureApplication).container
        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                // Turning "Keep the watch connected" off also stops it starting after boot.
                val wanted = container.bridgeSettings.startOnBoot.first() &&
                    container.bridgeSettings.keepConnected.first()
                if (wanted && BridgePermissions.canStart(context)) {
                    Log.i(TAG, "starting the bridge after boot")
                    BridgeService.start(context)
                }
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val TAG = "VentureBridge"
    }
}
