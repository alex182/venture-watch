package com.venturewatch.companion.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.venturewatch.companion.data.SettingsRepository
import com.venturewatch.ha.ApiCheck
import com.venturewatch.ha.HaUrl
import com.venturewatch.ha.UrlProblem
import com.venturewatch.ha.UrlValidation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

fun interface ApiChecker {
    suspend fun check(baseUrl: String, token: String): ApiCheck
}

/** Problems with the form, shown next to the field they belong to. */
enum class FormError { Url, HttpNotAllowed, TokenMissing }

sealed interface ActionStatus {
    data object Idle : ActionStatus

    data object Working : ActionStatus

    data object Saved : ActionStatus

    data class Tested(val result: ApiCheck) : ActionStatus
}

data class SettingsUiState(
    /** False until saved settings are loaded; the form is hidden until then so a load can't overwrite typing. */
    val loaded: Boolean = false,
    val url: String = "",
    val urlProblem: UrlProblem? = null,
    /** What the user typed. Empty while a token is stored means "keep the stored token". */
    val tokenInput: String = "",
    val hasStoredToken: Boolean = false,
    val tokenVisible: Boolean = false,
    val allowInsecureHttp: Boolean = false,
    val error: FormError? = null,
    val status: ActionStatus = ActionStatus.Idle
) {
    val isHttp: Boolean get() = url.trim().startsWith("http://", ignoreCase = true)

    // Never let the token reach logs or crash reports through toString.
    override fun toString(): String =
        "SettingsUiState(loaded=$loaded, url=$url, urlProblem=$urlProblem, tokenInput=<redacted>, " +
            "hasStoredToken=$hasStoredToken, tokenVisible=$tokenVisible, allowInsecureHttp=$allowInsecureHttp, " +
            "error=$error, status=$status)"
}

class SettingsViewModel(private val repository: SettingsRepository, private val checker: ApiChecker) : ViewModel() {
    private val _state = MutableStateFlow(SettingsUiState())
    val state: StateFlow<SettingsUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            val saved = repository.current()
            _state.update {
                it.copy(
                    loaded = true,
                    url = saved.baseUrl,
                    allowInsecureHttp = saved.allowInsecureHttp,
                    hasStoredToken = saved.hasToken
                )
            }
        }
    }

    fun onUrlChange(value: String) = _state.update {
        it.copy(url = value, urlProblem = null, error = null, status = ActionStatus.Idle)
    }

    fun onTokenChange(value: String) = _state.update {
        it.copy(tokenInput = value, error = null, status = ActionStatus.Idle)
    }

    fun onToggleTokenVisible() = _state.update { it.copy(tokenVisible = !it.tokenVisible) }

    fun onAllowInsecureHttpChange(value: Boolean) = _state.update {
        it.copy(allowInsecureHttp = value, error = null, status = ActionStatus.Idle)
    }

    /** Returns the normalized URL, or null after setting the matching error. */
    private fun validated(): String? {
        val s = _state.value
        return when (val v = HaUrl.validate(s.url)) {
            is UrlValidation.Invalid -> {
                _state.update { it.copy(urlProblem = v.problem, error = FormError.Url) }
                null
            }

            is UrlValidation.Valid -> if (!v.isHttps && !s.allowInsecureHttp) {
                _state.update { it.copy(error = FormError.HttpNotAllowed) }
                null
            } else {
                v.url
            }
        }
    }

    fun save() {
        val url = validated() ?: return
        val s = _state.value
        val typed = s.tokenInput.trim()
        if (typed.isEmpty() && !s.hasStoredToken) {
            _state.update { it.copy(error = FormError.TokenMissing) }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(status = ActionStatus.Working) }
            repository.save(url, s.allowInsecureHttp, typed.ifEmpty { null })
            _state.update {
                it.copy(
                    url = url,
                    tokenInput = "",
                    tokenVisible = false,
                    hasStoredToken = true,
                    status = ActionStatus.Saved
                )
            }
        }
    }

    fun testConnection() {
        val url = validated() ?: return
        viewModelScope.launch {
            val token = _state.value.tokenInput.trim().ifEmpty { repository.token() }
            if (token.isNullOrEmpty()) {
                _state.update { it.copy(error = FormError.TokenMissing) }
                return@launch
            }
            _state.update { it.copy(status = ActionStatus.Working) }
            val result = checker.check(url, token)
            _state.update { it.copy(status = ActionStatus.Tested(result)) }
        }
    }
}
