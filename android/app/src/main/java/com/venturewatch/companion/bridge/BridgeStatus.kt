package com.venturewatch.companion.bridge

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map

/** The last notification forwarded to the watch. */
data class LastNotification(val title: String, val atMs: Long)

/** The last command the watch sent, and how the app answered it. */
data class LastCommand(val target: String, val op: String, val ok: Boolean, val error: String?, val atMs: Long)

/** Live state of the background bridge (T11), shown on the Home tab. */
class BridgeStatus {
    private val _running = MutableStateFlow(false)

    /** True while [BridgeService] runs in the foreground. */
    val running: StateFlow<Boolean> = _running.asStateFlow()

    internal fun setRunning(value: Boolean) {
        _running.value = value
    }

    private val _lastNotification = MutableStateFlow<LastNotification?>(null)
    val lastNotification: StateFlow<LastNotification?> = _lastNotification.asStateFlow()

    private val _lastCommand = MutableStateFlow<LastCommand?>(null)
    val lastCommand: StateFlow<LastCommand?> = _lastCommand.asStateFlow()

    fun notificationForwarded(n: LastNotification) {
        _lastNotification.value = n
    }

    fun commandHandled(c: LastCommand) {
        _lastCommand.value = c
    }
}

/** User settings for the bridge. */
class BridgeSettings(private val store: DataStore<Preferences>) {
    /** Start the bridge when the phone starts. Off by default. */
    val startOnBoot: Flow<Boolean> = store.data.map { it[START_ON_BOOT] ?: false }

    suspend fun setStartOnBoot(value: Boolean) {
        store.edit { it[START_ON_BOOT] = value }
    }

    /**
     * Keep the watch connected: start the bridge whenever the app opens. On by default;
     * it turns off only when the user stops the bridge (Home switch or notification).
     */
    val keepConnected: Flow<Boolean> = store.data.map { it[KEEP_CONNECTED] ?: true }

    suspend fun setKeepConnected(value: Boolean) {
        store.edit { it[KEEP_CONNECTED] = value }
    }

    private companion object {
        val START_ON_BOOT = booleanPreferencesKey("bridge_start_on_boot")
        val KEEP_CONNECTED = booleanPreferencesKey("bridge_keep_connected")
    }
}
