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

/** One forecast day: [d] is "Today" or a weekday ("Tue"). */
@Serializable
data class WeatherDay(val d: String, val cond: String, val hi: Int? = null, val lo: Int? = null)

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
    @SerialName("lock_s") val lockS: Int = 10
) : WatchMessage() {
    companion object {
        const val CAP = "settings"
        val WAKE_RANGE = 1..120
        val LOCK_RANGE = 0..600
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
    is WatchSettings -> copy(id = id)
    is Ping -> copy(id = id)
    is Pong -> copy(id = id)
}
