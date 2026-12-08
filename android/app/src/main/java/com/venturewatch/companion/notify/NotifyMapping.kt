package com.venturewatch.companion.notify

import com.venturewatch.protocol.Limits
import com.venturewatch.protocol.Notify
import java.time.OffsetDateTime
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** What a `venture_watch_notify` event asks for (docs/ha-setup.md). */
sealed interface HaNotifyRequest {
    data class Show(val notify: Notify) : HaNotifyRequest

    data class Clear(val tag: String) : HaNotifyRequest

    data class Invalid(val reason: String) : HaNotifyRequest
}

object NotifyMapping {
    const val EVENT_TYPE = "venture_watch_notify"
    const val DEFAULT_TITLE = "Home Assistant"

    /**
     * Maps the event's data to a watch message. Fields: `title`, `message`, `priority`
     * (`low`, `normal`, `high`; also 0/1/2), `tag` (optional; empty means none), and
     * `clear: true` with a `tag` to remove that notification instead.
     * [timeFired] is the event's ISO time; the watch shows it ([nowMs] if missing).
     */
    fun fromEvent(data: JsonObject, timeFired: String?, nowMs: Long): HaNotifyRequest {
        val tag = text(data, "tag")?.trim()?.takeIf { it.isNotEmpty() }
        if ((data["clear"] as? JsonPrimitive)?.booleanOrNull == true) {
            return if (tag != null) HaNotifyRequest.Clear(tag) else HaNotifyRequest.Invalid("clear needs a tag")
        }
        val title = text(data, "title")?.trim().orEmpty()
        val body = (text(data, "message") ?: text(data, "body"))?.trim().orEmpty()
        if (title.isEmpty() && body.isEmpty()) return HaNotifyRequest.Invalid("no title or message")
        val ts = timeFired?.let { runCatching { OffsetDateTime.parse(it).toEpochSecond() }.getOrNull() }
            ?: (nowMs / 1000)
        return HaNotifyRequest.Show(
            Notify(
                0,
                title = Limits.truncate(title.ifEmpty { DEFAULT_TITLE }, Limits.TITLE_MAX),
                body = Limits.truncate(body, Limits.BODY_MAX),
                prio = priority(text(data, "priority")),
                tag = tag,
                ts = ts
            )
        )
    }

    fun priority(value: String?): Int = when (value?.trim()?.lowercase()) {
        "low", "silent", "0" -> Notify.PRIO_SILENT
        "high", "urgent", "critical", "2" -> Notify.PRIO_URGENT
        else -> Notify.PRIO_NORMAL
    }

    private fun text(data: JsonObject, key: String): String? = (data[key] as? JsonPrimitive)?.contentOrNull
}
