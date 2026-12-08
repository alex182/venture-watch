package com.venturewatch.companion.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** Non-secret connection settings. The token itself is only in [SecretStore]. */
data class HaSettings(
    val baseUrl: String = "",
    /** Plain HTTP is refused unless the user turns this on (see docs/decisions.md). */
    val allowInsecureHttp: Boolean = false,
    val hasToken: Boolean = false
)

class SettingsRepository(private val prefs: DataStore<Preferences>, private val secrets: SecretStore) {
    private object Keys {
        val baseUrl = stringPreferencesKey("ha_base_url")
        val allowHttp = booleanPreferencesKey("ha_allow_insecure_http")
        val hasToken = booleanPreferencesKey("ha_has_token")
    }

    val settings: Flow<HaSettings> = prefs.data.map {
        HaSettings(
            baseUrl = it[Keys.baseUrl] ?: "",
            allowInsecureHttp = it[Keys.allowHttp] ?: false,
            hasToken = it[Keys.hasToken] ?: false
        )
    }

    suspend fun current(): HaSettings = settings.first()

    suspend fun token(): String? = secrets.get(TOKEN)

    /** Saves URL and flag; replaces the token only when [token] is non-null (null = keep the stored one). */
    suspend fun save(baseUrl: String, allowInsecureHttp: Boolean, token: String?) {
        if (token != null) {
            if (token.isEmpty()) secrets.remove(TOKEN) else secrets.put(TOKEN, token)
        }
        prefs.edit {
            it[Keys.baseUrl] = baseUrl
            it[Keys.allowHttp] = allowInsecureHttp
            if (token != null) it[Keys.hasToken] = token.isNotEmpty()
        }
    }

    private companion object {
        const val TOKEN = "ha_token"
    }
}
