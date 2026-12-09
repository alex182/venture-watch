package com.venturewatch.protocol

/** Size limits from docs/protocol.md §4. Lengths are in Unicode code points. */
object Limits {
    const val TITLE_MAX = 32
    const val BODY_MAX = 160
    const val NAME_MAX = 16
    const val MAX_ENTITIES = 8
    const val WEATHER_COND_MAX = 14
    const val WEATHER_DAYS_MAX = 7

    const val MAX_CAMERAS = 12
    const val CAMERA_NAME_MAX = 20

    /** Width and height of a camera picture the watch may ask for. */
    val IMAGE_SIDE = 16..240

    const val MEDIA_TITLE_MAX = 60
    const val MEDIA_TEXT_MAX = 40

    /** Hours in one `hourly` message (one day). */
    const val HOURS_MAX = 24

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
                it.copy(
                    d = truncate(it.d, 5),
                    cond = truncate(it.cond, WEATHER_COND_MAX),
                    pop = it.pop?.coerceIn(0, 100)
                )
            }
        )

        is Hourly -> msg.copy(
            hours = msg.hours.take(HOURS_MAX).map {
                it.copy(cond = truncate(it.cond, WEATHER_COND_MAX), pop = it.pop?.coerceIn(0, 100))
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

        is Cameras -> msg.copy(
            items = msg.items.take(MAX_CAMERAS).map { it.copy(name = truncate(it.name, CAMERA_NAME_MAX)) }
        )

        is Media -> msg.copy(
            app = msg.app?.let { truncate(it, CAMERA_NAME_MAX) },
            title = msg.title?.let { truncate(it, MEDIA_TITLE_MAX) },
            artist = msg.artist?.let { truncate(it, MEDIA_TEXT_MAX) },
            album = msg.album?.let { truncate(it, MEDIA_TEXT_MAX) },
            vol = msg.vol.coerceIn(0, 100),
            pos = msg.pos?.coerceAtLeast(0),
            art = msg.art?.take(16)
        )

        is Queue -> msg.copy(
            items = msg.items.take(Queue.MAX_ITEMS).map {
                it.copy(title = truncate(it.title, MEDIA_TEXT_MAX), artist = it.artist?.let { a -> truncate(a, 30) })
            }
        )

        is Players -> msg.copy(
            items = msg.items.take(Players.MAX_ITEMS).map {
                it.copy(
                    name = truncate(it.name, CAMERA_NAME_MAX),
                    app = it.app?.let { a -> truncate(a, CAMERA_NAME_MAX) },
                    title = it.title?.let { t -> truncate(t, MEDIA_TITLE_MAX) },
                    sub = it.sub?.let { t -> truncate(t, MEDIA_TEXT_MAX) },
                    st = it.st.take(12),
                    vol = it.vol?.coerceIn(0, 100),
                    pos = it.pos?.coerceAtLeast(0),
                    art = it.art?.take(16)
                )
            }
        )

        is StateUpdate -> msg.copy(bri = msg.bri?.coerceIn(0, 100))

        is Command -> msg.copy(bri = msg.bri?.coerceIn(0, 100))

        else -> msg
    }
}
