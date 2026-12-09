package com.venturewatch.companion.media

import android.service.notification.NotificationListenerService
import com.venturewatch.companion.VentureApplication

/**
 * Exists only so that the user can give the app notification access, which Android requires
 * to read what is playing (MediaSessionManager). It does not read or keep any notification.
 */
class MediaListenerService : NotificationListenerService() {
    override fun onListenerConnected() = refresh()

    override fun onListenerDisconnected() = refresh()

    private fun refresh() {
        (applicationContext as VentureApplication).container.mediaBridge.refreshAccess()
    }
}
