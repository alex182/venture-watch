package com.venturewatch.companion.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

enum class TransportKind { Virtual, Bluetooth }

/** Which watch transport to use. Only debug builds ([allowVirtual]) can use [TransportKind.Virtual]. */
class WatchSettingsRepository(private val prefs: DataStore<Preferences>, private val allowVirtual: Boolean) {
    val default: TransportKind = if (allowVirtual) TransportKind.Virtual else TransportKind.Bluetooth

    private val key = stringPreferencesKey("watch_transport")

    val transport: Flow<TransportKind> = prefs.data.map { p ->
        val stored = p[key]?.let { runCatching { TransportKind.valueOf(it) }.getOrNull() } ?: default
        if (stored == TransportKind.Virtual && !allowVirtual) TransportKind.Bluetooth else stored
    }.distinctUntilChanged()

    suspend fun setTransport(kind: TransportKind) {
        prefs.edit { it[key] = kind.name }
    }
}
