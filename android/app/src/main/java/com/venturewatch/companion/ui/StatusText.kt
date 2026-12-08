package com.venturewatch.companion.ui

import android.content.res.Resources
import com.venturewatch.companion.R
import com.venturewatch.ha.HaConnectionState
import com.venturewatch.transport.WatchLinkState

/** Words for connection states, shared by the Home tab and the bridge notification. */
object StatusText {
    fun ha(res: Resources, state: HaConnectionState, configured: Boolean = true): String = when {
        !configured -> res.getString(R.string.home_ha_not_set_up)

        state == HaConnectionState.Connected -> res.getString(R.string.ha_state_connected)

        state == HaConnectionState.Connecting || state == HaConnectionState.Authenticating ->
            res.getString(R.string.lights_ha_status_connecting)

        state is HaConnectionState.AuthFailed -> res.getString(R.string.lights_ha_status_auth_failed)

        else -> res.getString(R.string.status_not_connected)
    }

    fun watch(res: Resources, state: WatchLinkState, chosen: Boolean = true): String = when (state) {
        WatchLinkState.Disconnected ->
            if (chosen) {
                res.getString(
                    R.string.watch_state_disconnected
                )
            } else {
                res.getString(R.string.home_watch_not_chosen)
            }

        WatchLinkState.Scanning -> res.getString(R.string.watch_state_scanning)

        WatchLinkState.Pairing -> res.getString(R.string.watch_state_pairing)

        WatchLinkState.Connecting -> res.getString(R.string.watch_state_connecting)

        is WatchLinkState.Connected -> res.getString(R.string.watch_state_connected, state.info.name)

        is WatchLinkState.Failed -> res.getString(R.string.watch_state_failed, state.reason)
    }
}
