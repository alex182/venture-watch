package com.venturewatch.companion.ha

import com.venturewatch.companion.data.HaSettings
import com.venturewatch.companion.data.SettingsRepository
import com.venturewatch.ha.HaUrl
import com.venturewatch.ha.HaWebSocketClient
import com.venturewatch.ha.UrlValidation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Keeps [client] connected with the saved settings: starts it when a valid URL and token
 * are saved, restarts it when they change, and stops it otherwise.
 * (T11 moves the lifetime of this into BridgeService.)
 */
class HaConnectionManager(
    private val settings: SettingsRepository,
    private val client: HaWebSocketClient,
    private val scope: CoroutineScope
) {
    fun start() {
        scope.launch {
            settings.settings.distinctUntilChanged().collect { apply(it) }
        }
    }

    private suspend fun apply(s: HaSettings) {
        val valid = HaUrl.validate(s.baseUrl) as? UrlValidation.Valid
        val token = if (s.hasToken) settings.token() else null
        if (valid == null || token.isNullOrEmpty() || (!valid.isHttps && !s.allowInsecureHttp)) {
            client.stop()
        } else {
            client.start(valid.url, token)
        }
    }
}
