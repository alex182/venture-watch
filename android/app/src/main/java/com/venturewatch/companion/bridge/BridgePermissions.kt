package com.venturewatch.companion.bridge

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat

/**
 * Runtime permissions the bridge asks for when the user turns it on
 * (checked against developer.android.com, December 2026):
 * - POST_NOTIFICATIONS (Android 13+): to show the bridge's notification and its Stop button.
 * - BLUETOOTH_CONNECT (Android 12+): to talk to the watch. On Android 14+ a `connectedDevice`
 *   foreground service also needs it (or a similar permission) granted before it starts.
 * - ACCESS_LOCAL_NETWORK (apps targeting Android 17+): to reach Home Assistant at a local
 *   address (192.168.x.x, 10.x, .local). It is in the Nearby devices group with Bluetooth,
 *   so Android usually doesn't ask a second time.
 */
object BridgePermissions {
    const val SDK_LOCAL_NETWORK = 37

    fun wanted(): List<String> = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= SDK_LOCAL_NETWORK) add(Manifest.permission.ACCESS_LOCAL_NETWORK)
    }

    fun missing(context: Context): List<String> = wanted().filterNot { granted(context, it) }

    /** True if Android will let the `connectedDevice` foreground service start. */
    fun canStart(context: Context): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
        granted(context, Manifest.permission.BLUETOOTH_CONNECT)

    fun canPostNotifications(context: Context): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        granted(context, Manifest.permission.POST_NOTIFICATIONS)

    /** False when Android 17+ would block connections to Home Assistant on the local network. */
    fun hasLocalNetwork(context: Context): Boolean = Build.VERSION.SDK_INT < SDK_LOCAL_NETWORK ||
        granted(context, Manifest.permission.ACCESS_LOCAL_NETWORK)

    fun isBatteryExempt(context: Context): Boolean =
        context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) ?: true

    private fun granted(context: Context, permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
}
