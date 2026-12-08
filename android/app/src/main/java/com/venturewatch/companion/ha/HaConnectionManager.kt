package com.venturewatch.companion.ha

import com.venturewatch.companion.data.HaSettings
import com.venturewatch.companion.data.SettingsRepository
import com.venturewatch.ha.HaUrl
import com.venturewatch.ha.HaWebSocketClient
import com.venturewatch.ha.UrlValidation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Keeps [client] connected with the saved settings while [wanted] (see [connectionWanted]):
 * starts it when a valid URL and token are saved, restarts it when they change, and stops
 * it otherwise or when the connection is no longer wanted.
 */
class HaConnectionManager(
    private val settings: SettingsRepository,
    private val client: HaWebSocketClient,
    private val scope: CoroutineScope,
    private val wanted: Flow<Boolean>
) {
    fun start() {
        scope.launch {
            combine(settings.settings.distinctUntilChanged(), wanted.distinctUntilChanged()) { s, w -> s to w }
                .collectLatest { (s, w) -> if (w) apply(s) else client.stop() }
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
