package com.venturewatch.companion.brightness

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import com.venturewatch.protocol.Brightness
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** The watch's brightness: automatic (the phone's light sensor) or a level set by hand. */
data class BrightnessSetting(val auto: Boolean, val manualPct: Int)

/** Settings → Watch brightness; the watch changes it too (`brightness` from the watch). */
class WatchBrightnessSettings(private val store: DataStore<Preferences>) {
    val setting: Flow<BrightnessSetting> = store.data.map {
        BrightnessSetting(it[AUTO] ?: true, (it[MANUAL] ?: WatchBrightnessMath.DEFAULT_PCT).coerceIn(Brightness.RANGE))
    }

    suspend fun setAuto(auto: Boolean) {
        store.edit { it[AUTO] = auto }
    }

    /** A level by hand: automatic is turned off. */
    suspend fun setManual(pct: Int) {
        store.edit {
            it[AUTO] = false
            it[MANUAL] = pct.coerceIn(WatchBrightnessMath.MIN_PCT, 100)
        }
    }

    private companion object {
        val AUTO = booleanPreferencesKey("watch_brightness_auto")
        val MANUAL = intPreferencesKey("watch_brightness_pct")
    }
}

object WatchBrightnessMath {
    const val DEFAULT_PCT = 60
    const val MIN_PCT = 5

    /** The automatic level only follows the light when it moves by this much. */
    const val STEP_PCT = 5

    /**
     * The watch's brightness for the light around the phone, in lux: 10% in the dark, about
     * 40% indoors at night (10 lux), 70% in a lit room (100 lux), full in daylight (1000 lux+).
     */
    fun levelFor(lux: Float): Int = (10 + 30 * log10(1.0 + lux.coerceAtLeast(0f))).roundToInt().coerceIn(10, 100)

    /** A new automatic level, or [last] when the light barely changed (no flicker). */
    fun follow(last: Int?, level: Int): Int =
        if (last == null || abs(level - last) >= STEP_PCT || level == 100 || level == 10) level else last

    /** What the watch is sent: by hand, or the light's level (the hand level while the phone has none yet). */
    fun message(setting: BrightnessSetting, ambient: Int?): Brightness = if (setting.auto) {
        Brightness(0, ambient ?: setting.manualPct, auto = true)
    } else {
        Brightness(0, setting.manualPct, auto = false)
    }
}
