package com.venturewatch.companion.diag

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.CopyOnWriteArraySet
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What a log line is about. The Log tab filters by this. */
enum class LogCategory { Ha, Watch, Notify, Command, Error }

data class LogEntry(val atMs: Long, val category: LogCategory, val text: String)

/**
 * The last [capacity] diagnostic events, in memory only (T14): HA connection changes, events from HA,
 * messages to and from the watch (summaries), notifications, commands and errors.
 *
 * Secrets never get in: every line is passed through [Redact.secrets] with the registered secrets
 * (the HA token) before it is stored or handed to [sink], so the Log tab and a shared log are clean.
 */
class EventLog(
    private val capacity: Int = CAPACITY,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val sink: (LogEntry) -> Unit = {}
) {
    private val secrets = CopyOnWriteArraySet<String>()
    private val buffer = ArrayDeque<LogEntry>(capacity)
    private val _entries = MutableStateFlow<List<LogEntry>>(emptyList())

    /** Oldest first. */
    val entries: StateFlow<List<LogEntry>> = _entries.asStateFlow()

    /** Registers a value that must never appear in the log, such as the HA token. */
    fun addSecret(secret: String) {
        if (secret.length >= Redact.MIN_SECRET_LENGTH) secrets += secret
    }

    fun log(category: LogCategory, text: String) {
        val entry = LogEntry(clockMs(), category, Redact.secrets(text, secrets))
        synchronized(buffer) {
            if (buffer.size == capacity) buffer.removeFirst()
            buffer.addLast(entry)
            _entries.value = buffer.toList()
        }
        sink(entry)
    }

    fun clear() = synchronized(buffer) {
        buffer.clear()
        _entries.value = emptyList()
    }

    companion object {
        const val CAPACITY = 500
    }
}

object Redact {
    const val TOKEN = "[token]"
    const val HOST = "[ha-host]"
    const val MIN_SECRET_LENGTH = 8

    private val bearer = Regex("""(?i)(bearer\s+)[^\s"',;]+""")
    private val tokenField = Regex("""(?i)("?(?:access_token|token|api_password)"?\s*[:=]\s*"?)[^\s"',;}]+""")
    private val jwt = Regex("""eyJ[A-Za-z0-9_-]{5,}\.[A-Za-z0-9_-]{5,}\.[A-Za-z0-9_-]+""")

    /** Removes known secrets, and anything shaped like a token, from [text]. */
    fun secrets(text: String, known: Collection<String>): String {
        var out = text
        for (s in known) if (s.isNotEmpty()) out = out.replace(s, TOKEN)
        out = jwt.replace(out, TOKEN)
        out = bearer.replace(out) { it.groupValues[1] + TOKEN }
        out = tokenField.replace(out) { it.groupValues[1] + TOKEN }
        return out
    }

    /** Replaces the HA host name or address with [HOST], ignoring case. */
    fun host(text: String, host: String?): String =
        if (host.isNullOrBlank()) text else text.replace(host, HOST, ignoreCase = true)
}

object LogFormat {
    private val time = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")

    fun tag(c: LogCategory) = when (c) {
        LogCategory.Ha -> "HA"
        LogCategory.Watch -> "WATCH"
        LogCategory.Notify -> "NOTIFY"
        LogCategory.Command -> "CMD"
        LogCategory.Error -> "ERROR"
    }

    fun line(e: LogEntry, zone: ZoneId = ZoneId.systemDefault()): String =
        "${time.format(Instant.ofEpochMilli(e.atMs).atZone(zone))} ${tag(e.category)} ${e.text}"

    /** Plain text for "Share log": a header, then oldest first. */
    fun shareText(
        entries: List<LogEntry>,
        header: String,
        hideHost: String?,
        zone: ZoneId = ZoneId.systemDefault()
    ): String = buildString {
        appendLine(header)
        for (e in entries) appendLine(Redact.host(line(e, zone), hideHost))
    }
}
