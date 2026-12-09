package com.venturewatch.ha

import java.io.IOException
import java.io.InterruptedIOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request

/** Result of `GET /api/`, which answers `{"message": "API running."}` when the token is valid. */
sealed interface ApiCheck {
    data object Ok : ApiCheck

    /** 401/403: Home Assistant is there but rejected the token. */
    data object Unauthorized : ApiCheck

    /** Something answered, but not like Home Assistant (wrong body, 404, ...). */
    data class NotHomeAssistant(val httpCode: Int) : ApiCheck

    data class HttpError(val httpCode: Int) : ApiCheck

    data object Timeout : ApiCheck

    /** DNS, refused connection, TLS failure, cleartext blocked, ... [reason] is safe to show (no token). */
    data class Unreachable(val reason: String) : ApiCheck
}

/**
 * Minimal Home Assistant REST client. Never logs requests or the token.
 * Checked against HA 2026.12.1: `GET /api/` -> 200 `{"message":"API running."}`, 401 without a valid token.
 */
class HaRestClient(private val http: OkHttpClient) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun checkApi(baseUrl: String, token: String): ApiCheck = withContext(Dispatchers.IO) {
        val request = try {
            Request.Builder()
                .url(baseUrl.trimEnd('/') + "/api/")
                .header("Authorization", "Bearer $token")
                .get()
                .build()
        } catch (e: IllegalArgumentException) {
            return@withContext ApiCheck.Unreachable("Invalid address")
        }
        try {
            http.newCall(request).execute().use { response ->
                when (response.code) {
                    200 -> if (isApiRunning(response.body.string())) ApiCheck.Ok else ApiCheck.NotHomeAssistant(200)
                    401, 403 -> ApiCheck.Unauthorized
                    404 -> ApiCheck.NotHomeAssistant(404)
                    else -> ApiCheck.HttpError(response.code)
                }
            }
        } catch (_: InterruptedIOException) {
            ApiCheck.Timeout
        } catch (e: IOException) {
            ApiCheck.Unreachable(e.javaClass.simpleName)
        }
    }

    /**
     * The camera's current picture (`GET /api/camera_proxy/<entity>`), usually a JPEG, or null if
     * Home Assistant has none or can't be reached. Pictures over [maxBytes] are refused.
     */
    suspend fun cameraSnapshot(
        baseUrl: String,
        token: String,
        entityId: String,
        maxBytes: Long = 8_000_000
    ): ByteArray? = image(baseUrl, token, "/api/camera_proxy/$entityId", maxBytes)

    /**
     * A picture Home Assistant serves at [path] (a media player's `entity_picture`, such as
     * `/api/media_player_proxy/media_player.tv?token=...`), or null. Only paths on Home Assistant
     * itself: the token is never sent anywhere else.
     */
    suspend fun image(baseUrl: String, token: String, path: String, maxBytes: Long = 8_000_000): ByteArray? =
        withContext(Dispatchers.IO) {
            if (!path.startsWith("/")) return@withContext null
            val request = try {
                Request.Builder()
                    .url(baseUrl.trimEnd('/') + path)
                    .header("Authorization", "Bearer $token")
                    .get()
                    .build()
            } catch (_: IllegalArgumentException) {
                return@withContext null
            }
            try {
                http.newCall(request).execute().use { response ->
                    val body = response.body
                    if (response.code != 200 || body.contentLength() > maxBytes) return@use null
                    body.bytes().takeIf { it.isNotEmpty() && it.size <= maxBytes }
                }
            } catch (_: IOException) {
                null
            }
        }

    private fun isApiRunning(body: String): Boolean = try {
        json.parseToJsonElement(body).jsonObject["message"]?.jsonPrimitive?.content == "API running."
    } catch (_: IllegalArgumentException) {
        false
    }
}
