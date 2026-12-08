package com.venturewatch.protocol

/** Size limits from docs/protocol.md §4. Lengths are in Unicode code points. */
object Limits {
    const val TITLE_MAX = 32
    const val BODY_MAX = 160
    const val NAME_MAX = 16
    const val MAX_ENTITIES = 8
    const val WEATHER_COND_MAX = 14
    const val WEATHER_DAYS_MAX = 3

    /** Largest reassembled message, in UTF-8 bytes, that either side has to accept. */
    const val MESSAGE_MAX_BYTES = 4096

    const val ELLIPSIS = "…"

    /** Shortens [text] to at most [max] code points, ending in "…" when cut. Never splits a surrogate pair. */
    fun truncate(text: String, max: Int): String {
        require(max >= 1)
        val count = text.codePointCount(0, text.length)
        if (count <= max) return text
        val end = text.offsetByCodePoints(0, max - 1)
        return text.substring(0, end) + ELLIPSIS
    }

    /** Applies every limit the encoder enforces; other fields are clamped to their range. */
    fun normalize(msg: WatchMessage): WatchMessage = when (msg) {
        is Weather -> msg.copy(
            cond = truncate(msg.cond, WEATHER_COND_MAX),
            days = msg.days.take(WEATHER_DAYS_MAX).map {
                it.copy(d = truncate(it.d, 5), cond = truncate(it.cond, WEATHER_COND_MAX))
            }
        )

        is Notify -> msg.copy(
            title = truncate(msg.title, TITLE_MAX),
            body = truncate(msg.body, BODY_MAX),
            prio = msg.prio.coerceIn(Notify.PRIO_SILENT, Notify.PRIO_URGENT)
        )

        is Entities -> msg.copy(
            items = msg.items.take(MAX_ENTITIES).map { it.copy(name = truncate(it.name, NAME_MAX)) }
        )

        is StateUpdate -> msg.copy(bri = msg.bri?.coerceIn(0, 100))

        is Command -> msg.copy(bri = msg.bri?.coerceIn(0, 100))

        else -> msg
    }
}
