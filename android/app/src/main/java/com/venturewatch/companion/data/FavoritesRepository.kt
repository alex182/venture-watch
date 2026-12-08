package com.venturewatch.companion.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.venturewatch.protocol.Limits
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Ordered list of light entity ids shown on the watch. */
class FavoritesRepository(private val prefs: DataStore<Preferences>) {
    private val key = stringPreferencesKey("favorite_lights")
    private val namesKey = stringPreferencesKey("watch_names")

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

    /** Names the user chose for the watch, by entity id. Missing means HA's friendly name. */
    val watchNames: Flow<Map<String, String>> = prefs.data.map { decodeNames(it[namesKey]) }.distinctUntilChanged()

    /**
     * Sets the name shown on the watch for [entityId]: trimmed, line breaks and tabs become spaces,
     * cut to [Limits.NAME_MAX] characters. Blank or null goes back to Home Assistant's name.
     */
    suspend fun setWatchName(entityId: String, name: String?) {
        val clean = name?.replace(Regex("[\\t\\r\\n]+"), " ")?.trim()?.let { Limits.truncate(it, Limits.NAME_MAX) }
        prefs.edit {
            val names = decodeNames(it[namesKey]).toMutableMap()
            if (clean.isNullOrEmpty()) names.remove(entityId) else names[entityId] = clean
            it[namesKey] = names.entries.joinToString("\n") { (k, v) -> "$k\t$v" }
        }
    }

    private fun decodeNames(raw: String?): Map<String, String> = raw.orEmpty().split('\n').mapNotNull { line ->
        val tab = line.indexOf('\t')
        if (tab <= 0) null else line.substring(0, tab) to line.substring(tab + 1)
    }.toMap()

    private fun decode(raw: String?): List<String> = raw?.split('\n')?.filter { it.isNotBlank() } ?: emptyList()

    private fun encode(list: List<String>) = list.joinToString("\n")

    companion object {
        /** The watch screen is small: at most this many lights. */
        const val MAX_FAVORITES = 8
    }
}
