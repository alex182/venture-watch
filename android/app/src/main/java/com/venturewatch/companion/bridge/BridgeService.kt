package com.venturewatch.companion.bridge

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.venturewatch.companion.MainActivity
import com.venturewatch.companion.R
import com.venturewatch.companion.VentureApplication
import com.venturewatch.companion.ui.StatusText
import com.venturewatch.ha.HaConnectionState
import com.venturewatch.transport.WatchLinkState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Keeps Home Assistant and the watch connected while the app is in the background (T11).
 *
 * The connections themselves live in [com.venturewatch.companion.AppContainer]. While this
 * service runs, [BridgeStatus.running] is true, which keeps the HA client wanted
 * (see `connectionWanted`), and the service asks the watch to (re)connect. A foreground
 * service of type `connectedDevice` keeps the process alive. Its notification shows both
 * states and has a Stop button. Stopping tears both connections down.
 */
class BridgeService : Service() {
    private val container get() = (application as VentureApplication).container
    private var scope: CoroutineScope? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            // The user stopped it: don't start it again the next time the app opens.
            CoroutineScope(Dispatchers.IO).launch { container.bridgeSettings.setKeepConnected(false) }
            stopBridge()
            return START_NOT_STICKY
        }
        createChannel(this)
        val ha = container.haClient.state.value
        val watch = container.watchManager.state.value
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(this, ha, watch),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                } else {
                    0
                }
            )
        } catch (e: RuntimeException) {
            // SecurityException without the Bluetooth permission (Android 14+), or
            // ForegroundServiceStartNotAllowedException when started from the background.
            Log.w(TAG, "could not start in the foreground: ${e::class.simpleName}: ${e.message}")
            container.bridgeStatus.setRunning(false)
            stopSelf()
            return START_NOT_STICKY
        }
        if (scope == null) {
            Log.i(TAG, "bridge started")
            val s = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            scope = s
            container.bridgeStatus.setRunning(true)
            container.watchManager.connect()
            s.launch {
                combine(container.haClient.state, container.watchManager.state) { h, w -> h to w }
                    .distinctUntilChanged()
                    .collect { (h, w) -> updateNotification(h, w) }
            }
        }
        // Restarted by Android after it kills the process: onStartCommand runs again with a null intent.
        return START_STICKY
    }

    @SuppressLint("MissingPermission") // checked by canPostNotifications
    private fun updateNotification(ha: HaConnectionState, watch: WatchLinkState) {
        if (!BridgePermissions.canPostNotifications(this)) return
        NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, buildNotification(this, ha, watch))
    }

    private fun stopBridge() {
        Log.i(TAG, "bridge stopping")
        scope?.cancel()
        scope = null
        container.bridgeStatus.setRunning(false)
        container.watchManager.disconnect()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        scope?.cancel()
        scope = null
        container.bridgeStatus.setRunning(false)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "VentureBridge"
        const val ACTION_STOP = "com.venturewatch.companion.action.STOP_BRIDGE"
        const val CHANNEL_ID = "bridge"
        const val NOTIFICATION_ID = 1

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, BridgeService::class.java))
        }

        fun stop(context: Context) {
            context.startService(stopIntent(context))
        }

        private fun stopIntent(context: Context) = Intent(context, BridgeService::class.java).setAction(ACTION_STOP)

        fun createChannel(context: Context) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.bridge_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = context.getString(R.string.bridge_channel_description)
                setShowBadge(false)
            }
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }

        fun buildNotification(context: Context, ha: HaConnectionState, watch: WatchLinkState): Notification {
            val res = context.resources
            // Words, not just icons or colors: "Home Assistant: Connected", "Watch: Connecting".
            val text = res.getString(
                R.string.bridge_notification_text,
                StatusText.ha(res, ha),
                StatusText.watch(res, watch)
            )
            val open = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val stop = PendingIntent.getService(context, 1, stopIntent(context), PendingIntent.FLAG_IMMUTABLE)
            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_bridge)
                .setContentTitle(res.getString(R.string.bridge_notification_title))
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .addAction(R.drawable.ic_stop, res.getString(R.string.bridge_stop), stop)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .build()
        }
    }
}
