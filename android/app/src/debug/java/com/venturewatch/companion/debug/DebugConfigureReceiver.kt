package com.venturewatch.companion.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.venturewatch.companion.VentureApplication
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Debug builds only. Saves the Home Assistant URL from the intent and the token from
 * a file pushed with `adb push` to the app's external files dir, then deletes that file.
 * The token is never logged and never passed as an intent extra.
 */
class DebugConfigureReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_TEST_NOTIFY) return sendTestNotification(context)
        val url = intent.getStringExtra("url") ?: return
        val allowHttp = intent.getBooleanExtra("allow_http", false)
        val file = File(context.getExternalFilesDir(null), TOKEN_FILE)
        val pending = goAsync()
        val container = (context.applicationContext as VentureApplication).container
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val token = file.takeIf { it.exists() }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
                container.settingsRepository.save(url, allowHttp, token)
                Log.i(
                    TAG,
                    "configured url=$url allowHttp=$allowHttp token=${if (token != null) "updated" else "unchanged"}"
                )
            } finally {
                file.delete()
                pending.finish()
            }
        }
    }

    /** Sends the Watch tab's test notification, for checking the bridge in the background (T11). */
    private fun sendTestNotification(context: Context) {
        val container = (context.applicationContext as VentureApplication).container
        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                Log.i(
                    TAG,
                    "test notification: ${container.watchSync.sendTestNotification()}, " +
                        "ha=${container.haClient.state.value}, watch=${container.watchManager.state.value}"
                )
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_TEST_NOTIFY = "com.venturewatch.companion.DEBUG_TEST_NOTIFY"
        const val TOKEN_FILE = "ha-token.txt"
        private const val TAG = "VentureDebug"
    }
}
