package com.venturewatch.protocol

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

sealed interface DecodeResult {
    data class Ok(val message: WatchMessage) : DecodeResult

    /** [id] is the message id when it could be read, so the receiver can send a failed [Ack]. */
    data class Error(val err: String, val id: Int?, val detail: String) : DecodeResult
}

/** JSON <-> [WatchMessage] (docs/protocol.md §4). */
object MessageCodec {
    val json = Json {
        classDiscriminator = "t"
        encodeDefaults = true
        explicitNulls = false
        ignoreUnknownKeys = true
    }

    /** Applies [Limits.normalize] and returns the UTF-8 JSON. */
    fun encode(msg: WatchMessage): ByteArray {
        require(msg.id in 0..0xFFFF) { "id must be a uint16" }
        val bytes = json.encodeToString(WatchMessage.serializer(), Limits.normalize(msg)).encodeToByteArray()
        require(bytes.size <= Limits.MESSAGE_MAX_BYTES) {
            "message is ${bytes.size} bytes, max ${Limits.MESSAGE_MAX_BYTES}"
        }
        return bytes
    }

    fun decode(bytes: ByteArray): DecodeResult {
        val obj: JsonObject = try {
            json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)).jsonObject
        } catch (e: Exception) {
            return DecodeResult.Error(Ack.ERR_BAD_JSON, null, e.message ?: "not a JSON object")
        }
        val id = obj["id"]?.jsonPrimitive?.intOrNull?.takeIf { it in 0..0xFFFF }
        val type = obj["t"]?.jsonPrimitive?.content
        if (type == null || type !in KNOWN_TYPES) {
            return DecodeResult.Error(Ack.ERR_UNKNOWN_TYPE, id, "unknown type: $type")
        }
        if (id == null) return DecodeResult.Error(Ack.ERR_BAD_FIELD, null, "missing or invalid id")
        val msg = try {
            json.decodeFromJsonElement(WatchMessage.serializer(), obj)
        } catch (e: SerializationException) {
            return DecodeResult.Error(Ack.ERR_BAD_FIELD, id, e.message ?: "bad field")
        } catch (e: IllegalArgumentException) {
            return DecodeResult.Error(Ack.ERR_BAD_FIELD, id, e.message ?: "bad field")
        }
        validate(msg)?.let { return DecodeResult.Error(Ack.ERR_BAD_FIELD, id, it) }
        return DecodeResult.Ok(msg)
    }

    private fun validate(msg: WatchMessage): String? = when (msg) {
        is Notify -> if (msg.prio !in 0..2) "prio out of range" else null

        is StateUpdate -> if (msg.bri != null && msg.bri !in 0..100) "bri out of range" else null

        is Command -> when {
            msg.bri != null && msg.bri !in 0..100 -> "bri out of range"

            msg.op == CommandOp.Set && msg.on == null && msg.bri == null && msg.color == null ->
                "set needs on, bri or color"

            msg.color != null && msg.color !in Command.COLORS -> "unknown color"

            else -> null
        }

        is Ack -> if (msg.ack !in 0..0xFFFF) "ack out of range" else null

        is WatchSettings -> when {
            msg.wakeS !in WatchSettings.WAKE_RANGE -> "wake_s out of range"
            msg.lockS !in WatchSettings.LOCK_RANGE -> "lock_s out of range"
            msg.stepGoal != null && msg.stepGoal !in WatchSettings.STEP_GOAL_RANGE -> "step_goal out of range"
            else -> null
        }

        is Hourly -> when {
            msg.day !in 0 until Limits.WEATHER_DAYS_MAX -> "day out of range"
            msg.hours.size > Limits.HOURS_MAX -> "too many hours"
            msg.hours.any { it.h !in 0..23 } -> "h out of range"
            msg.hours.any { it.pop != null && it.pop !in 0..100 } -> "pop out of range"
            else -> null
        }

        is Cameras -> if (msg.items.size > Limits.MAX_CAMERAS) "too many cameras" else null

        is SnapRequest -> if (msg.w !in Limits.IMAGE_SIDE || msg.h !in Limits.IMAGE_SIDE) "size out of range" else null

        is CameraImage -> when {
            msg.w !in Limits.IMAGE_SIDE || msg.h !in Limits.IMAGE_SIDE -> "size out of range"
            msg.parts !in 0..CameraImage.MAX_PARTS -> "parts out of range"
            msg.parts == 0 && msg.err == null -> "parts 0 needs err"
            msg.parts > 0 && msg.part !in 0 until msg.parts -> "part out of range"
            msg.data.length > CameraImage.DATA_PER_PART -> "data too long"
            else -> null
        }

        is MediaCommand -> when {
            msg.op == MediaOp.PlayItem && msg.qid == null -> "play_item needs qid"
            msg.op == MediaOp.Power -> "power is for players"
            else -> null
        }

        is StepsDay -> when {
            !DATE.matches(msg.date) -> "date is not YYYY-MM-DD"
            msg.hours.size != 24 -> "hours needs 24 counts"
            msg.hours.any { it !in 0..65_535 } -> "hour count out of range"
            msg.total != msg.hours.sum() -> "total is not the sum of hours"
            else -> null
        }

        is Players -> when {
            msg.items.size > Players.MAX_ITEMS -> "too many players"
            msg.items.any { it.vol != null && it.vol !in 0..100 } -> "vol out of range"
            msg.items.any { (it.pos ?: 0) < 0 || (it.dur ?: 0) < 0 } -> "pos out of range"
            else -> null
        }

        is Brightness -> if (msg.pct !in Brightness.RANGE) "pct out of range" else null

        is PlayerCommand -> if (msg.op !in PlayerCommand.OPS) "not a player op" else null

        is Queue -> if (msg.items.size > Queue.MAX_ITEMS) "too many items" else null

        is Media -> when {
            msg.vol !in 0..100 -> "vol out of range"
            (msg.pos ?: 0) < 0 || (msg.dur ?: 0) < 0 -> "pos out of range"
            else -> null
        }

        else -> null
    }

    private val DATE = Regex("""\d{4}-\d{2}-\d{2}""")

    private val KNOWN_TYPES = setOf(
        "hello", "notify", "notify_clear", "entities", "state", "cmd", "ack",
        "time", "weather", "hourly", "settings", "cameras", "snap", "img", "find", "media", "media_cmd", "queue",
        "steps", "players", "player_cmd", "brightness",
        "ping", "pong"
    )
}
