package com.venturewatch.companion.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** Which Home Assistant `weather.*` entity the watch's clock screen shows; null for none. */
class WeatherSettings(private val store: DataStore<Preferences>) {
    val entityId: Flow<String?> = store.data.map { it[ENTITY]?.takeIf(String::isNotBlank) }

    suspend fun setEntityId(id: String?) {
        store.edit { if (id == null) it.remove(ENTITY) else it[ENTITY] = id }
    }

    private companion object {
        val ENTITY = stringPreferencesKey("weather_entity")
    }
}
