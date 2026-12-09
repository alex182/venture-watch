package com.venturewatch.companion.findphone

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.venturewatch.companion.MainActivity
import com.venturewatch.companion.R
import com.venturewatch.companion.VentureApplication
import com.venturewatch.companion.bridge.BridgePermissions

/** "Finding your phone" with a Stop button, while it rings. Silent itself: [AlarmRinger] makes the noise. */
class FindPhoneNotification(private val context: Context) : FindPhoneNotice {
    @SuppressLint("MissingPermission") // checked by canPostNotifications
    override fun show() {
        if (!BridgePermissions.canPostNotifications(context)) return
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.find_channel),
                NotificationManager.IMPORTANCE_HIGH
            )
                .apply { setSound(null, null) }
        )
        val stop = PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, StopReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_bridge)
            .setContentTitle(context.getString(R.string.find_ringing_title))
            .setContentText(context.getString(R.string.find_ringing_text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(R.drawable.ic_stop, context.getString(R.string.find_stop), stop)
            .build()
        NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, n)
    }

    override fun hide() {
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
    }

    /** The notification's Stop button. */
    class StopReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            (context.applicationContext as VentureApplication).container.phoneFinder.stop("notification")
        }
    }

    companion object {
        const val CHANNEL_ID = "find_phone"
        const val NOTIFICATION_ID = 7
    }
}
