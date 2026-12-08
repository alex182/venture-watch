package com.venturewatch.companion.notify

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json

/** Notification settings and the persisted watch queue (T12), in the app's DataStore. */
class NotifyStore(private val store: DataStore<Preferences>) {
    /** Also show HA notifications as phone notifications. Off by default. */
    val showOnPhone: Flow<Boolean> = store.data.map { it[SHOW_ON_PHONE] ?: false }

    /** How long a notification waits for the watch, in minutes. */
    val ttlMinutes: Flow<Int> = store.data.map { it[TTL_MINUTES] ?: DEFAULT_TTL_MINUTES }

    suspend fun setShowOnPhone(value: Boolean) {
        store.edit { it[SHOW_ON_PHONE] = value }
    }

    suspend fun setTtlMinutes(value: Int) {
        store.edit { it[TTL_MINUTES] = value }
    }

    suspend fun loadQueue(): List<QueuedNotify> {
        val raw = store.data.first()[QUEUE] ?: return emptyList()
        return runCatching { json.decodeFromString<List<QueuedNotify>>(raw) }.getOrDefault(emptyList())
    }

    suspend fun saveQueue(items: List<QueuedNotify>) {
        store.edit { it[QUEUE] = json.encodeToString(items) }
    }

    companion object {
        const val DEFAULT_TTL_MINUTES = 30
        val TTL_CHOICES = listOf(10, 30, 60, 120)
        private val SHOW_ON_PHONE = booleanPreferencesKey("notify_show_on_phone")
        private val TTL_MINUTES = intPreferencesKey("notify_ttl_minutes")
        private val QUEUE = stringPreferencesKey("notify_queue")
        private val json = Json { ignoreUnknownKeys = true }
    }
}
