package com.venturewatch.companion.notify

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.venturewatch.companion.MainActivity
import com.venturewatch.companion.R
import com.venturewatch.companion.bridge.BridgePermissions
import com.venturewatch.protocol.Notify
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

/**
 * Optional (Settings → "Also show on this phone"): HA notifications as phone notifications.
 * Urgent ones use a high-importance channel; silent ones don't make a sound.
 * A tag maps to the Android notification tag, so the same tag replaces, and clear cancels it.
 */
class PhoneNotifications(private val context: Context, private val enabled: Flow<Boolean>) {
    private val ids = AtomicInteger(100)

    fun createChannels() {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_NORMAL,
                context.getString(R.string.phone_channel_normal),
                NotificationManager.IMPORTANCE_DEFAULT
            )
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_URGENT,
                context.getString(R.string.phone_channel_urgent),
                NotificationManager.IMPORTANCE_HIGH
            )
        )
    }

    @SuppressLint("MissingPermission") // checked by canPostNotifications
    suspend fun show(n: Notify) {
        if (!enabled.first() || !BridgePermissions.canPostNotifications(context)) return
        createChannels()
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val channel = if (n.prio >= Notify.PRIO_URGENT) CHANNEL_URGENT else CHANNEL_NORMAL
        val notification = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_stat_bridge)
            .setContentTitle(n.title)
            .setContentText(n.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(n.body))
            .setWhen(n.ts * 1000)
            .setShowWhen(true)
            .setSilent(n.prio == Notify.PRIO_SILENT)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        // Same tag → same (tag, id) → replaced. Untagged ones each get their own id.
        if (n.tag != null) {
            NotificationManagerCompat.from(context).notify(TAG_PREFIX + n.tag, TAGGED_ID, notification)
        } else {
            NotificationManagerCompat.from(context).notify(ids.incrementAndGet(), notification)
        }
    }

    fun cancel(tag: String) {
        NotificationManagerCompat.from(context).cancel(TAG_PREFIX + tag, TAGGED_ID)
    }

    companion object {
        const val CHANNEL_NORMAL = "ha_notifications"
        const val CHANNEL_URGENT = "ha_urgent"
        private const val TAG_PREFIX = "ha:"
        private const val TAGGED_ID = 2
    }
}
