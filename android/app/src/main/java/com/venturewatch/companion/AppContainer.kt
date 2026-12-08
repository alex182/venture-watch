package com.venturewatch.companion

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import com.venturewatch.companion.data.AndroidKeystoreKey
import com.venturewatch.companion.data.EncryptedSecretStore
import com.venturewatch.companion.data.SecretStore
import com.venturewatch.companion.data.SettingsRepository
import com.venturewatch.companion.ui.settings.ApiChecker
import com.venturewatch.ha.HaRestClient
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

private val Context.settingsStore: DataStore<Preferences> by preferencesDataStore(name = "settings")
private val Context.secretsStore: DataStore<Preferences> by preferencesDataStore(name = "secrets")

/** Manual dependency injection: one instance per process, owned by [VentureApplication]. */
class AppContainer(context: Context) {
    private val app = context.applicationContext

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    val secretStore: SecretStore = EncryptedSecretStore(app.secretsStore) { AndroidKeystoreKey.get() }

    val settingsRepository = SettingsRepository(app.settingsStore, secretStore)

    val haRestClient = HaRestClient(httpClient)

    val apiChecker = ApiChecker { url, token -> haRestClient.checkApi(url, token) }
}
