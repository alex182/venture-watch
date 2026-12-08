package com.venturewatch.companion.ui.settings

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.venturewatch.companion.data.SecretStore
import com.venturewatch.companion.data.SettingsRepository
import com.venturewatch.ha.ApiCheck
import com.venturewatch.ha.UrlProblem
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class, kotlinx.coroutines.DelicateCoroutinesApi::class)
class SettingsViewModelTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob())

    // A real thread for viewModelScope: DataStore work completes on its own threads.
    private val mainThread = newSingleThreadContext("test-main")
    private val secrets = object : SecretStore {
        val map = mutableMapOf<String, String>()

        override suspend fun put(name: String, value: String) {
            map[name] = value
        }

        override suspend fun get(name: String) = map[name]

        override suspend fun remove(name: String) {
            map.remove(name)
        }
    }
    private lateinit var repo: SettingsRepository
    private val checked = mutableListOf<Pair<String, String>>()
    private var checkResult: ApiCheck = ApiCheck.Ok

    @Before
    fun setUp() {
        Dispatchers.setMain(mainThread)
        repo = SettingsRepository(
            PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "settings.preferences_pb") },
            secrets
        )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        mainThread.close()
        scope.cancel()
    }

    /** A view model whose saved settings have finished loading. */
    private fun vm() = SettingsViewModel(repo) { url, token ->
        checked += url to token
        checkResult
    }.also { vm -> await(vm) { it.loaded } }

    /** Actions run on DataStore's own thread; wait for them to finish. */
    private fun await(
        vm: SettingsViewModel,
        condition: (SettingsUiState) -> Boolean = { it.status !is ActionStatus.Working }
    ) = runBlocking { withTimeout(5_000) { vm.state.first(condition) } }

    private fun SettingsViewModel.saveAndWait() {
        save()
        await(this) { it.status == ActionStatus.Saved }
    }

    private fun SettingsViewModel.testAndWait() {
        testConnection()
        await(this) { it.status is ActionStatus.Tested }
    }

    @Test
    fun invalidUrlShowsSpecificProblem() {
        val vm = vm()
        vm.onUrlChange("homeassistant.local:8123")
        vm.save()
        assertEquals(FormError.Url, vm.state.value.error)
        assertEquals(UrlProblem.MissingScheme, vm.state.value.urlProblem)
    }

    @Test
    fun httpIsRefusedUntilAllowed() {
        val vm = vm()
        vm.onUrlChange("http://homeassistant:8123")
        vm.onTokenChange("tok")
        vm.save()
        assertEquals(FormError.HttpNotAllowed, vm.state.value.error)
        vm.onAllowInsecureHttpChange(true)
        vm.saveAndWait()
        assertNull(vm.state.value.error)
        assertEquals(ActionStatus.Saved, vm.state.value.status)
    }

    @Test
    fun saveStoresTokenSecretlyAndClearsField() = runBlocking {
        val vm = vm()
        vm.onUrlChange(" HTTPS://HA.example.com/ ")
        vm.onTokenChange("  my-token  ")
        vm.saveAndWait()
        assertEquals("my-token", secrets.map["ha_token"])
        val s = repo.current()
        assertEquals("https://ha.example.com", s.baseUrl)
        assertTrue(s.hasToken)
        assertEquals("", vm.state.value.tokenInput)
        assertTrue(vm.state.value.hasStoredToken)
    }

    @Test
    fun emptyTokenKeepsStoredOneAndMissingTokenIsAnError() = runBlocking {
        val first = vm()
        first.onUrlChange("https://ha.example.com")
        first.save()
        assertEquals(FormError.TokenMissing, first.state.value.error)

        first.onTokenChange("keep-me")
        first.saveAndWait()
        val second = vm() // like reopening the screen
        assertTrue(second.state.value.hasStoredToken)
        second.onUrlChange("https://ha2.example.com")
        second.saveAndWait()
        assertEquals("keep-me", secrets.map["ha_token"])
    }

    @Test
    fun testConnectionUsesTypedOrStoredTokenAndReportsResult() = runBlocking {
        val vm = vm()
        vm.onUrlChange("https://ha.example.com")
        vm.onTokenChange("typed")
        checkResult = ApiCheck.Unauthorized
        vm.testAndWait()
        assertEquals("https://ha.example.com" to "typed", checked.last())
        assertEquals(ActionStatus.Tested(ApiCheck.Unauthorized), vm.state.value.status)

        vm.saveAndWait()
        vm.onTokenChange("")
        checkResult = ApiCheck.Ok
        vm.testAndWait()
        assertEquals("typed", checked.last().second)
        assertEquals(ActionStatus.Tested(ApiCheck.Ok), vm.state.value.status)
    }

    @Test
    fun toStringNeverContainsToken() {
        val vm = vm()
        vm.onTokenChange("super-secret-token")
        assertFalse(vm.state.value.toString().contains("super-secret-token"))
    }
}
