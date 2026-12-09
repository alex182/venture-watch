package com.venturewatch.companion.tv

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Settings → TV on the watch: which Home Assistant media players the watch's TV app shows, in
 * order. Null until the user picks: then every player named like a Shield ([TvMapping.autoPick]).
 */
class TvSettings(private val store: DataStore<Preferences>) {
    val chosen: Flow<List<String>?> = store.data.map { p ->
        p[CHOSEN]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
    }

    suspend fun setChosen(ids: List<String>) {
        store.edit { it[CHOSEN] = ids.distinct().joinToString(",") }
    }

    /** Adds [id] at the end, or removes it. [current] is what the watch shows now (the automatic pick included). */
    suspend fun toggle(id: String, current: List<String>) {
        setChosen(if (id in current) current - id else current + id)
    }

    /** Back to the automatic pick. */
    suspend fun reset() {
        store.edit { it.remove(CHOSEN) }
    }

    private companion object {
        val CHOSEN = stringPreferencesKey("tv_players")
    }
}
