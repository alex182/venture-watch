package com.venturewatch.companion.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.io.File
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EncryptedSecretStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val token = "eyJhbGciOiJIUzI1NiJ9.dev-token-value.sig"

    /** Each call is a fresh DataStore on the same file, like the app restarting. */
    private fun <T> withStore(file: File, block: suspend (EncryptedSecretStore) -> T): T {
        val scope = CoroutineScope(SupervisorJob())
        try {
            val ds = PreferenceDataStoreFactory.create(scope = scope) { file }
            var result: T? = null
            kotlinx.coroutines.runBlocking { result = block(EncryptedSecretStore(ds) { key }) }
            @Suppress("UNCHECKED_CAST")
            return result as T
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun survivesRestartAndNeverStoresPlaintext() = runTest {
        val file = File(tmp.root, "secrets.preferences_pb")
        withStore(file) { it.put("ha_token", token) }
        assertEquals(token, withStore(file) { it.get("ha_token") })
        assertFalse("plaintext token found on disk", String(file.readBytes(), Charsets.ISO_8859_1).contains(token))
    }

    @Test
    fun removeAndMissing() = runTest {
        val file = File(tmp.root, "s2.preferences_pb")
        withStore(file) {
            assertNull(it.get("ha_token"))
            it.put("ha_token", token)
            it.remove("ha_token")
            assertNull(it.get("ha_token"))
        }
    }

    @Test
    fun undecryptableValueReadsAsAbsent() = runTest {
        val file = File(tmp.root, "s3.preferences_pb")
        withStore(file) { it.put("ha_token", token) }
        val otherKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val scope = CoroutineScope(SupervisorJob())
        val ds = PreferenceDataStoreFactory.create(scope = scope) { file }
        assertNull(EncryptedSecretStore(ds) { otherKey }.get("ha_token"))
        scope.cancel()
    }
}
