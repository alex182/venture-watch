package com.venturewatch.companion.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** The watch's screen lock: how long a double press shows the screen while locked. */
class WatchScreenSettings(private val store: DataStore<Preferences>) {
    val wakeSeconds: Flow<Int> = store.data.map { it[WAKE] ?: DEFAULT_WAKE_S }

    suspend fun setWakeSeconds(seconds: Int) {
        store.edit { it[WAKE] = seconds }
    }

    /** Seconds without a touch or press before the watch locks itself; 0 = never. */
    val autoLockSeconds: Flow<Int> = store.data.map { it[AUTO_LOCK] ?: DEFAULT_AUTO_LOCK_S }

    suspend fun setAutoLockSeconds(seconds: Int) {
        store.edit { it[AUTO_LOCK] = seconds }
    }

    companion object {
        const val DEFAULT_WAKE_S = 10
        val CHOICES = listOf(5, 10, 20, 30, 60)
        const val DEFAULT_AUTO_LOCK_S = 10
        const val NEVER = 0
        val AUTO_LOCK_CHOICES = listOf(10, 20, 30, 60, 120, NEVER)
        private val WAKE = intPreferencesKey("watch_wake_seconds")
        private val AUTO_LOCK = intPreferencesKey("watch_auto_lock_seconds")
    }
}
