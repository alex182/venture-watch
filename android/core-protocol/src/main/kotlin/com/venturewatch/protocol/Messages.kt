package com.venturewatch.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Every message of protocol v1 (docs/protocol.md §4). On the wire each is one JSON
 * object whose `t` field names the type. [id] is a uint16 that wraps around; `ack`
 * refers to it.
 */
@Serializable
sealed class WatchMessage {
    abstract val id: Int

    /** True for messages the receiver must answer with an [Ack]. */
    val needsAck: Boolean get() = this !is Ack && this !is Ping && this !is Pong
}

@Serializable
@SerialName("hello")
data class Hello(override val id: Int, val v: Int, val name: String, val caps: List<String> = emptyList()) :
    WatchMessage()

@Serializable
@SerialName("notify")
data class Notify(
    override val id: Int,
    val title: String,
    val body: String,
    val prio: Int = PRIO_NORMAL,
    val tag: String? = null,
    /** Unix time in seconds when Home Assistant sent it. */
    val ts: Long
) : WatchMessage() {
    companion object {
        const val PRIO_SILENT = 0
        const val PRIO_NORMAL = 1
        const val PRIO_URGENT = 2
    }
}

@Serializable
@SerialName("notify_clear")
data class NotifyClear(override val id: Int, val tag: String) : WatchMessage()

@Serializable
data class EntityInfo(
    val eid: String,
    val name: String,
    val kind: String = KIND_LIGHT,
    val dim: Boolean,
    /** Lights only: `true` when it has warm/cool white (color temperature); omitted otherwise. */
    val ct: Boolean? = null,
    /** Lights only: `true` when it can show colors (red, green, blue); omitted otherwise. */
    val rgb: Boolean? = null
) {
    companion object {
        const val KIND_LIGHT = "light"

        /** An on/off switch (`switch.*`): like a light without brightness. */
        const val KIND_SWITCH = "switch"

        /** A door lock: `on` in `state` means locked, `st` gives the detail. Never dimmable. */
        const val KIND_LOCK = "lock"
    }
}

@Serializable
@SerialName("entities")
data class Entities(override val id: Int, val items: List<EntityInfo>) : WatchMessage()

@Serializable
@SerialName("state")
data class StateUpdate(
    override val id: Int,
    val eid: String,
    /** Lights: on. Locks: locked. */
    val on: Boolean,
    val bri: Int? = null,
    /** Locks only: one of the LOCK_* values. */
    val st: String? = null
) : WatchMessage() {
    companion object {
        const val LOCK_LOCKED = "locked"
        const val LOCK_UNLOCKED = "unlocked"
        const val LOCK_LOCKING = "locking"
        const val LOCK_UNLOCKING = "unlocking"
        const val LOCK_JAMMED = "jammed"
        const val LOCK_OPEN = "open"
        const val LOCK_UNAVAILABLE = "unavailable"
    }
}

@Serializable
enum class CommandOp {
    @SerialName("toggle")
    Toggle,

    @SerialName("set")
    Set
}

@Serializable
@SerialName("cmd")
data class Command(
    override val id: Int,
    val eid: String,
    val op: CommandOp,
    val on: Boolean? = null,
    val bri: Int? = null,
    /** `set` for a light: one of [COLORS]; turns the light on in that color. */
    val color: String? = null
) : WatchMessage() {
    companion object {
        const val COLOR_WARM = "warm"
        const val COLOR_COOL = "cool"
        const val COLOR_RED = "red"
        const val COLOR_GREEN = "green"
        const val COLOR_BLUE = "blue"

        /** Warm and cool need `ct` or `rgb`; red, green and blue need `rgb`. */
        val COLORS = listOf(COLOR_WARM, COLOR_COOL, COLOR_RED, COLOR_GREEN, COLOR_BLUE)
    }
}

@Serializable
@SerialName("ack")
data class Ack(override val id: Int, val ack: Int, val ok: Boolean, val err: String? = null) : WatchMessage() {
    companion object {
        const val ERR_BAD_JSON = "bad_json"
        const val ERR_UNKNOWN_TYPE = "unknown_type"
        const val ERR_BAD_FIELD = "bad_field"
        const val ERR_UNKNOWN_ENTITY = "unknown_entity"
        const val ERR_BUSY = "busy"
        const val ERR_FAILED = "failed"
        const val ERR_HA_OFFLINE = "ha_offline"

        /** The user turned off unlocking from the watch on the phone. */
        const val ERR_NOT_ALLOWED = "not_allowed"
    }
}

@Serializable
@SerialName("time")
data class Time(
    override val id: Int,
    /** Unix time in seconds (UTC). */
    val epoch: Long,
    @SerialName("tz_offset_min") val tzOffsetMin: Int
) : WatchMessage()

/**
 * Weather for the watch's clock screen (docs/protocol.md "weather"). Sent only to watches whose
 * hello lists the `weather` cap. [cond] is short words ("Partly cloudy"); an empty [cond] clears
 * the weather (the user picked none). [temp], `hi` and `lo` are whole degrees in [unit] (C or F).
 */
@Serializable
@SerialName("weather")
data class Weather(
    override val id: Int,
    val cond: String,
    val temp: Int? = null,
    val unit: String = UNIT_C,
    val days: List<WeatherDay> = emptyList()
) : WatchMessage() {
    companion object {
        const val UNIT_C = "C"
        const val UNIT_F = "F"
        const val CAP = "weather"
    }
}

/** One forecast day: [d] is "Today" or a weekday ("Tue"); [pop] is the chance of rain or snow in percent. */
@Serializable
data class WeatherDay(val d: String, val cond: String, val hi: Int? = null, val lo: Int? = null, val pop: Int? = null)

/**
 * The hourly forecast for one day of the last [Weather] (docs/protocol.md "hourly"): [day] is the
 * index into its `days`. Sent only to watches with the `hourly` cap; an empty [hours] means none.
 */
@Serializable
@SerialName("hourly")
data class Hourly(override val id: Int, val day: Int, val hours: List<WeatherHour> = emptyList()) : WatchMessage() {
    companion object {
        const val CAP = "hourly"
    }
}

/** One hour: [h] is the local hour (0-23), [temp] whole degrees in the weather's unit, [pop] percent. */
@Serializable
data class WeatherHour(val h: Int, val cond: String, val temp: Int? = null, val pop: Int? = null)

/**
 * Watch options set in the phone app (docs/protocol.md "settings"), sent after each connect to
 * watches with the `settings` cap. [wakeS]: how long a double press shows the locked screen.
 */
@Serializable
@SerialName("settings")
data class WatchSettings(
    override val id: Int,
    @SerialName("wake_s") val wakeS: Int,
    /** Lock after this many seconds without a touch or press; 0 = never. */
    @SerialName("lock_s") val lockS: Int = 10,
    /** The daily step goal the watch's Steps app shows; absent: the watch keeps its own. */
    @SerialName("step_goal") val stepGoal: Int? = null
) : WatchMessage() {
    companion object {
        const val CAP = "settings"
        val WAKE_RANGE = 1..120
        val LOCK_RANGE = 0..600
        val STEP_GOAL_RANGE = 100..100_000
    }
}

/**
 * Watch → phone: the steps of one local day by hour ("steps"), from the watch's step counter.
 * Sent when the day's count changes (today at most once a minute) and, for each day the watch
 * keeps (7), after each connect. A later message for the same [date] replaces the earlier one.
 */
@Serializable
@SerialName("steps")
data class StepsDay(
    override val id: Int,
    /** The watch's local date, "2026-12-09". */
    val date: String,
    /** 24 counts: hour 0 (00:00-00:59) to hour 23. */
    val hours: List<Int>,
    val total: Int
) : WatchMessage() {
    companion object {
        const val CAP = "steps"
    }
}

/**
 * The cameras the watch can show (docs/protocol.md "cameras"), sent to watches with the `cameras`
 * cap after each connect and when the list changes. Up to [Limits.MAX_CAMERAS].
 */
@Serializable
@SerialName("cameras")
data class Cameras(override val id: Int, val items: List<CameraInfo>) : WatchMessage() {
    companion object {
        const val CAP = "cameras"
    }
}

@Serializable
data class CameraInfo(val eid: String, val name: String)

/** Watch → phone: please send a picture of [eid], cropped to fill [w] x [h] pixels. */
@Serializable
@SerialName("snap")
data class SnapRequest(override val id: Int, val eid: String, val w: Int, val h: Int) : WatchMessage()

/**
 * Phone → watch: one part of a JPEG picture of [eid], [w] x [h] pixels ("img"). [data] is base64;
 * the parts of one picture are sent in order, [part] 0 until [parts], before any other picture.
 * A picture that could not be had is one message with [parts] 0 and [err].
 */
@Serializable
@SerialName("img")
data class CameraImage(
    override val id: Int,
    val eid: String,
    val w: Int,
    val h: Int,
    val part: Int = 0,
    val parts: Int,
    /** When the picture was taken (fetched from Home Assistant), Unix seconds. */
    val ts: Long? = null,
    val data: String = "",
    val err: String? = null
) : WatchMessage() {
    companion object {
        /** Base64 characters per part: the whole message stays well under 4096 bytes. */
        const val DATA_PER_PART = 3000
        const val MAX_PARTS = 24

        /** Splits [jpeg] into the messages that carry it, or null if it is too big. */
        fun split(eid: String, w: Int, h: Int, ts: Long?, jpeg: ByteArray): List<CameraImage>? {
            val b64 = java.util.Base64.getEncoder().encodeToString(jpeg)
            val chunks = b64.chunked(DATA_PER_PART)
            if (chunks.isEmpty() || chunks.size > MAX_PARTS) return null
            return chunks.mapIndexed { i, c -> CameraImage(0, eid, w, h, i, chunks.size, ts, c) }
        }

        fun failed(eid: String, w: Int, h: Int, err: String) = CameraImage(0, eid, w, h, parts = 0, err = err)
    }
}

/**
 * Find my phone (docs/protocol.md "find"). Watch → phone: [on] true rings the phone, false stops
 * it. Phone → watch (watches with the `find` cap): whether it is ringing now, sent when that
 * changes, including when it was stopped on the phone or timed out, and after each connect.
 */
@Serializable
@SerialName("find")
data class FindPhone(override val id: Int, val on: Boolean) : WatchMessage() {
    companion object {
        const val CAP = "find"
    }
}

/**
 * What is playing on the phone (docs/protocol.md "media"), sent to watches with the `media` cap
 * after each connect and when the track, play state, position (seek) or volume changes.
 * [active] false: nothing is playing or paused, the other fields but [access], [vol] and [muted]
 * are absent. [access] false: the app may not read media sessions (Android notification access);
 * buttons still work through media keys but nothing about the track is known.
 */
@Serializable
@SerialName("media")
data class Media(
    override val id: Int,
    val active: Boolean,
    val access: Boolean = true,
    /** The playing app's name. */
    val app: String? = null,
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val playing: Boolean = false,
    /** Position in ms when this was sent; the watch advances it itself while [playing]. */
    val pos: Long? = null,
    /** Track length in ms, absent when unknown (live streams). */
    val dur: Long? = null,
    /** Volume of the player, 0..100. */
    val vol: Int = 0,
    val muted: Boolean = false,
    /**
     * Changes when the album art changes; absent when there is none. The watch asks for the art
     * with `snap` of [ART_EID].
     */
    val art: String? = null
) : WatchMessage() {
    companion object {
        const val CAP = "media"

        /** The `snap` / `img` entity of the album art. */
        const val ART_EID = "media"
    }
}

/**
 * Watch → phone: a media button ("media_cmd"). The phone acks, then sends a fresh [Media].
 * [MediaOp.Queue] asks for the player's [Queue]; [MediaOp.PlayItem] plays the queue entry [qid].
 */
@Serializable
@SerialName("media_cmd")
data class MediaCommand(override val id: Int, val op: MediaOp, val qid: Long? = null) : WatchMessage()

/**
 * Phone → watch, the answer to `media_cmd` `queue`: part of the player's queue around the song
 * that plays now ([cur], absent when the player doesn't say), in order. Empty when the player
 * has no queue it shares.
 */
@Serializable
@SerialName("queue")
data class Queue(override val id: Int, val items: List<QueueEntry>, val cur: Long? = null) : WatchMessage() {
    companion object {
        const val MAX_ITEMS = 20
    }
}

@Serializable
data class QueueEntry(val qid: Long, val title: String, val artist: String? = null)

/**
 * TVs and other media players in Home Assistant (docs/protocol.md "players"), for the watch's TV
 * app: sent to watches with the `players` cap after each connect and when any of them changes.
 * Up to [MAX_ITEMS], in the order the watch shows them.
 */
@Serializable
@SerialName("players")
data class Players(override val id: Int, val items: List<PlayerInfo>) : WatchMessage() {
    companion object {
        const val CAP = "players"
        const val MAX_ITEMS = 4
    }
}

/**
 * One player. [st] is Home Assistant's state: [ST_PLAYING], [ST_PAUSED], [ST_IDLE], [ST_ON],
 * [ST_OFF], [ST_STANDBY], [ST_BUFFERING] or [ST_UNAVAILABLE]. [sub] is the artist, or the
 * series and episode. [pos] and [dur] are in ms as in [Media]; [vol] is absent when unknown.
 * [art] changes when the picture changes: the watch asks for it with `snap` of [eid].
 */
@Serializable
data class PlayerInfo(
    val eid: String,
    val name: String,
    val st: String,
    val app: String? = null,
    val title: String? = null,
    val sub: String? = null,
    val pos: Long? = null,
    val dur: Long? = null,
    val vol: Int? = null,
    val muted: Boolean = false,
    val art: String? = null
) {
    companion object {
        const val ST_PLAYING = "playing"
        const val ST_PAUSED = "paused"
        const val ST_IDLE = "idle"
        const val ST_ON = "on"
        const val ST_OFF = "off"
        const val ST_STANDBY = "standby"
        const val ST_BUFFERING = "buffering"
        const val ST_UNAVAILABLE = "unavailable"
    }
}

/**
 * Watch → phone: a button for the player [eid] ("player_cmd"): [MediaOp.Toggle], [MediaOp.Next],
 * [MediaOp.Prev], [MediaOp.VolumeUp], [MediaOp.VolumeDown], [MediaOp.Mute] or [MediaOp.Power].
 * The phone acks once Home Assistant has done it; the new state follows in `players`.
 */
@Serializable
@SerialName("player_cmd")
data class PlayerCommand(override val id: Int, val eid: String, val op: MediaOp) : WatchMessage() {
    companion object {
        val OPS = setOf(
            MediaOp.Toggle,
            MediaOp.Next,
            MediaOp.Prev,
            MediaOp.VolumeUp,
            MediaOp.VolumeDown,
            MediaOp.Mute,
            MediaOp.Power
        )
    }
}

@Serializable
enum class MediaOp {
    @SerialName("toggle")
    Toggle,

    @SerialName("next")
    Next,

    @SerialName("prev")
    Prev,

    @SerialName("vol_up")
    VolumeUp,

    @SerialName("vol_down")
    VolumeDown,

    /** Mutes, or unmutes when muted. */
    @SerialName("mute")
    Mute,

    /** Asks for the queue. */
    @SerialName("queue")
    Queue,

    /** Plays the queue entry `qid`. */
    @SerialName("play_item")
    PlayItem,

    /** Players only: turns it on when off or on standby, otherwise off. */
    @SerialName("power")
    Power
}

/**
 * The watch's screen brightness (docs/protocol.md "brightness"), both ways. Phone → watch
 * (watches with the `brightness` cap): the level to use now, [pct] 1..100, and whether it
 * follows the phone's light sensor ([auto]); sent after each connect and when either changes.
 * Watch → phone: the user changed it on the watch: [auto] false sets [pct] by hand, [auto]
 * true goes back to the light sensor ([pct] is then what the watch shows now).
 */
@Serializable
@SerialName("brightness")
data class Brightness(override val id: Int, val pct: Int, val auto: Boolean) : WatchMessage() {
    companion object {
        const val CAP = "brightness"
        val RANGE = 1..100
    }
}

@Serializable
@SerialName("ping")
data class Ping(override val id: Int) : WatchMessage()

/** Answers a [Ping]; [id] is the ping's id. */
@Serializable
@SerialName("pong")
data class Pong(override val id: Int) : WatchMessage()

/** Hands out message ids 0..65535, wrapping around. */
class MessageIds(start: Int = 0) {
    private val next = java.util.concurrent.atomic.AtomicInteger(start and 0xFFFF)

    fun next(): Int = next.getAndUpdate { (it + 1) and 0xFFFF }
}

/** The same message with another id (the sender assigns ids when it sends). */
fun WatchMessage.withId(id: Int): WatchMessage = when (this) {
    is Hello -> copy(id = id)
    is Notify -> copy(id = id)
    is NotifyClear -> copy(id = id)
    is Entities -> copy(id = id)
    is StateUpdate -> copy(id = id)
    is Command -> copy(id = id)
    is Ack -> copy(id = id)
    is Time -> copy(id = id)
    is Weather -> copy(id = id)
    is Hourly -> copy(id = id)
    is Cameras -> copy(id = id)
    is SnapRequest -> copy(id = id)
    is CameraImage -> copy(id = id)
    is FindPhone -> copy(id = id)
    is Media -> copy(id = id)
    is MediaCommand -> copy(id = id)
    is Queue -> copy(id = id)
    is Players -> copy(id = id)
    is Brightness -> copy(id = id)
    is PlayerCommand -> copy(id = id)
    is WatchSettings -> copy(id = id)
    is StepsDay -> copy(id = id)
    is Ping -> copy(id = id)
    is Pong -> copy(id = id)
}
