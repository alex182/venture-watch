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
            else -> null
        }

        else -> null
    }

    private val KNOWN_TYPES = setOf(
        "hello", "notify", "notify_clear", "entities", "state", "cmd", "ack",
        "time", "weather", "settings", "ping", "pong"
    )
}
