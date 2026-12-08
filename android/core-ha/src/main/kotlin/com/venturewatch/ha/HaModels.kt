package com.venturewatch.ha

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/** The subset of an HA entity state the app needs (lights). */
data class EntityState(
    val entityId: String,
    val state: String,
    val friendlyName: String?,
    /** 0-255 when on and dimmable, otherwise null. */
    val brightness: Int?,
    val supportedColorModes: List<String>,
    /** Every attribute as HA sent it (weather: temperature, temperature_unit, ...). */
    val attributes: JsonObject = JsonObject(emptyMap())
) {
    val isOn: Boolean get() = state == "on"

    /** `light`, `lock`, ... */
    val domain: String get() = entityId.substringBefore('.')

    val isLock: Boolean get() = domain == "lock"

    /** Locks: only "locked" counts; jammed, open or moving is not locked. */
    val isLocked: Boolean get() = state == "locked"
    val isAvailable: Boolean get() = state != "unavailable" && state != "unknown"

    /** Any color mode other than on/off implies brightness control. */
    val isDimmable: Boolean get() = supportedColorModes.any { it != "onoff" && it != "unknown" }

    /** Warm and cool white by color temperature. */
    val supportsColorTemp: Boolean get() = "color_temp" in supportedColorModes

    /** Any full-color mode. */
    val supportsRgb: Boolean get() = supportedColorModes.any { it in RGB_MODES }

    val displayName: String get() = friendlyName ?: entityId

    companion object {
        private val RGB_MODES = setOf("hs", "rgb", "rgbw", "rgbww", "xy")

        fun fromJson(obj: JsonObject): EntityState? {
            val id = obj["entity_id"].string() ?: return null
            val attrs = obj["attributes"] as? JsonObject ?: JsonObject(emptyMap())
            return EntityState(
                entityId = id,
                state = obj["state"].string() ?: "unknown",
                friendlyName = attrs["friendly_name"].string(),
                brightness = (attrs["brightness"] as? JsonPrimitive)?.let {
                    it.intOrNull
                        ?: it.contentOrNull?.toDoubleOrNull()?.toInt()
                },
                supportedColorModes = (attrs["supported_color_modes"] as? JsonArray)
                    ?.mapNotNull { it.string() } ?: emptyList(),
                attributes = attrs
            )
        }
    }
}

/** An HA event as delivered by `subscribe_events`. */
data class HaEvent(val eventType: String, val data: JsonObject, val timeFired: String?)

data class StateChanged(val entityId: String, val oldState: EntityState?, val newState: EntityState?)

/** Parses a `state_changed` event; null for other events or malformed data. */
fun HaEvent.asStateChanged(): StateChanged? {
    if (eventType != "state_changed") return null
    val id = data["entity_id"].string() ?: return null
    return StateChanged(
        entityId = id,
        oldState = (data["old_state"] as? JsonObject)?.let(EntityState::fromJson),
        newState = (data["new_state"] as? JsonObject)?.let(EntityState::fromJson)
    )
}

/** `target` of a `call_service` command. */
data class ServiceTarget(val entityIds: List<String>) {
    constructor(vararg ids: String) : this(ids.toList())
}

/** HA answered a command with `success: false`. [code] is HA's error code, e.g. `not_found`. */
class HaCommandException(val code: String, message: String) : Exception("$code: $message")

/** The command could not be sent because the client is not connected and authenticated. */
class HaNotConnectedException : Exception("Home Assistant is not connected")

internal fun kotlinx.serialization.json.JsonElement?.string(): String? = (this as? JsonPrimitive)?.takeIf {
    it.isString
}?.content

internal fun kotlinx.serialization.json.JsonElement?.bool(): Boolean? = (this as? JsonPrimitive)?.booleanOrNull

internal fun kotlinx.serialization.json.JsonElement?.int(): Int? = (this as? JsonPrimitive)?.intOrNull
