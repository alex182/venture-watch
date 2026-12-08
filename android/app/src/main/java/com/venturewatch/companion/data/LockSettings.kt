package com.venturewatch.companion.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** Door lock options. Locking from the watch is always allowed; unlocking can be turned off. */
class LockSettings(private val store: DataStore<Preferences>) {
    /** On by default. The watch still asks for a second press before it unlocks. */
    val allowWatchUnlock: Flow<Boolean> = store.data.map { it[ALLOW_WATCH_UNLOCK] ?: true }

    suspend fun setAllowWatchUnlock(value: Boolean) {
        store.edit { it[ALLOW_WATCH_UNLOCK] = value }
    }

    private companion object {
        val ALLOW_WATCH_UNLOCK = booleanPreferencesKey("lock_allow_watch_unlock")
    }
}
