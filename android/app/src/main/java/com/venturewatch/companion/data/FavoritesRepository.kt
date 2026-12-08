package com.venturewatch.companion.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Ordered list of light entity ids shown on the watch. */
class FavoritesRepository(private val prefs: DataStore<Preferences>) {
    private val key = stringPreferencesKey("favorite_lights")

    val favorites: Flow<List<String>> = prefs.data.map { decode(it[key]) }.distinctUntilChanged()

    /** Adds at the end. Returns false (and changes nothing) when the watch is already full. */
    suspend fun add(entityId: String): Boolean {
        var added = false
        prefs.edit {
            val list = decode(it[key])
            if (entityId !in list && list.size < MAX_FAVORITES) {
                it[key] = encode(list + entityId)
                added = true
            }
        }
        return added
    }

    suspend fun remove(entityId: String) {
        prefs.edit { it[key] = encode(decode(it[key]) - entityId) }
    }

    /** Moves [entityId] by [delta] positions (-1 = up), clamped to the list. */
    suspend fun move(entityId: String, delta: Int) {
        prefs.edit {
            val list = decode(it[key]).toMutableList()
            val from = list.indexOf(entityId)
            if (from >= 0) {
                val to = (from + delta).coerceIn(0, list.lastIndex)
                list.add(to, list.removeAt(from))
                it[key] = encode(list)
            }
        }
    }

    /** Replaces the order (used by drag-to-reorder). Unknown ids are ignored. */
    suspend fun reorder(newOrder: List<String>) {
        prefs.edit {
            val current = decode(it[key])
            it[key] = encode(newOrder.filter { id -> id in current } + current.filter { id -> id !in newOrder })
        }
    }

    private fun decode(raw: String?): List<String> = raw?.split('\n')?.filter { it.isNotBlank() } ?: emptyList()

    private fun encode(list: List<String>) = list.joinToString("\n")

    companion object {
        /** The watch screen is small: at most this many lights. */
        const val MAX_FAVORITES = 8
    }
}
