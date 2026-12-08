package com.venturewatch.companion.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import java.security.GeneralSecurityException
import java.util.Base64
import javax.crypto.SecretKey
import kotlinx.coroutines.flow.first

/**
 * [SecretStore] that keeps AES-GCM ciphertext (Base64) in a DataStore file.
 * In the app the key lives in the Android Keystore (see [AndroidKeystoreKey]); it never leaves secure hardware.
 * If decryption fails (key lost after a restore, data corrupted) the secret is treated as absent.
 */
class EncryptedSecretStore(private val store: DataStore<Preferences>, private val key: () -> SecretKey) : SecretStore {
    private fun prefKey(name: String) = stringPreferencesKey("secret_$name")

    private fun aad(name: String) = "venture-watch:$name".toByteArray()

    override suspend fun put(name: String, value: String) {
        val blob = AesGcm.encrypt(key(), value.toByteArray(Charsets.UTF_8), aad(name))
        store.edit { it[prefKey(name)] = Base64.getEncoder().encodeToString(blob) }
    }

    override suspend fun get(name: String): String? {
        val encoded = store.data.first()[prefKey(name)] ?: return null
        return try {
            String(AesGcm.decrypt(key(), Base64.getDecoder().decode(encoded), aad(name)), Charsets.UTF_8)
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    override suspend fun remove(name: String) {
        store.edit { it.remove(prefKey(name)) }
    }
}
