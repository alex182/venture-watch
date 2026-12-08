package com.venturewatch.companion

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.venturewatch.companion.data.AndroidKeystoreKey
import com.venturewatch.companion.data.EncryptedSecretStore
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

/** Real Android Keystore round trip (the JVM tests use a software key). */
@RunWith(AndroidJUnit4::class)
class KeystoreSecretStoreTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val alias = "venture_watch_test_key"
    private val file = File(context.filesDir, "keystore-test.preferences_pb")

    @After
    fun cleanUp() {
        AndroidKeystoreKey.delete(alias)
        file.delete()
    }

    private fun <T> withStore(block: suspend (EncryptedSecretStore) -> T): T {
        val scope = CoroutineScope(SupervisorJob())
        try {
            val ds = PreferenceDataStoreFactory.create(scope = scope) { file }
            return runBlocking { block(EncryptedSecretStore(ds) { AndroidKeystoreKey.get(alias) }) }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun tokenSurvivesRestartAndIsEncryptedOnDisk() {
        val token = "eyJhbGciOiJIUzI1NiJ9.instrumented-test-token.sig"
        withStore { it.put("ha_token", token) }
        assertEquals(token, withStore { it.get("ha_token") })
        assertFalse(String(file.readBytes(), Charsets.ISO_8859_1).contains(token))
    }
}
