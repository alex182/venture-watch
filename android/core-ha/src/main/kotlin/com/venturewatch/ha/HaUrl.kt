package com.venturewatch.ha

import java.net.URI
import java.net.URISyntaxException

/** Why a Home Assistant address was rejected. The app maps each to a plain-language message. */
enum class UrlProblem {
    Empty,
    MissingScheme,
    UnsupportedScheme,
    MissingHost,
    HasQueryOrFragment,
    Malformed
}

sealed interface UrlValidation {
    /** [url] is normalized: trimmed, lowercase scheme and host, no trailing slash. */
    data class Valid(val url: String, val isHttps: Boolean) : UrlValidation

    data class Invalid(val problem: UrlProblem) : UrlValidation
}

object HaUrl {
    /** Validates a Home Assistant base URL such as `https://ha.example.com` or `http://192.168.1.5:8123`. */
    fun validate(input: String): UrlValidation {
        val text = input.trim()
        if (text.isEmpty()) return UrlValidation.Invalid(UrlProblem.Empty)
        if (!text.contains("://")) return UrlValidation.Invalid(UrlProblem.MissingScheme)
        val afterScheme = text.substringAfter("://")
        if (afterScheme.isEmpty() || afterScheme.startsWith("/")) return UrlValidation.Invalid(UrlProblem.MissingHost)
        val uri = try {
            URI(text)
        } catch (_: URISyntaxException) {
            return UrlValidation.Invalid(UrlProblem.Malformed)
        }
        val scheme = uri.scheme?.lowercase() ?: return UrlValidation.Invalid(UrlProblem.MissingScheme)
        if (scheme != "http" && scheme != "https") return UrlValidation.Invalid(UrlProblem.UnsupportedScheme)
        val host = uri.host?.lowercase()
        if (host.isNullOrEmpty()) return UrlValidation.Invalid(UrlProblem.MissingHost)
        if (uri.rawQuery != null || uri.rawFragment != null) {
            return UrlValidation.Invalid(UrlProblem.HasQueryOrFragment)
        }
        val port = if (uri.port == -1) "" else ":${uri.port}"
        val path = (uri.rawPath ?: "").trimEnd('/')
        val hostPart = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
        return UrlValidation.Valid("$scheme://$hostPart$port$path", isHttps = scheme == "https")
    }
}
