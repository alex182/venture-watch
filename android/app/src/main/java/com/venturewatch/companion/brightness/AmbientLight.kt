package com.venturewatch.companion.brightness

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

/**
 * The light around the phone, in lux, from its light sensor: only while collected. While the
 * proximity sensor says something is right in front of it (a pocket, a bag, a call) the last
 * reading is kept, so the watch doesn't go dark when the phone is put away.
 */
class AmbientLight(context: Context) {
    private val sensors = context.getSystemService(SensorManager::class.java)
    private val lightSensor: Sensor? = sensors?.getDefaultSensor(Sensor.TYPE_LIGHT)
    private val proximitySensor: Sensor? = sensors?.getDefaultSensor(Sensor.TYPE_PROXIMITY)

    val hasSensor: Boolean get() = lightSensor != null

    /** The last reading, for the Settings screen; null before one or without a sensor. */
    private val _last = MutableStateFlow<Float?>(null)
    val last: StateFlow<Float?> = _last.asStateFlow()

    /** Debug builds: a pretend reading instead of the sensor's (scripts/e2e.sh). */
    val testLux = MutableStateFlow<Float?>(null)

    /** Lux, held while covered; nothing without a light sensor (unless [testLux] is set). */
    fun lux(): Flow<Float> = callbackFlow {
        var test: Float? = null
        var covered = false
        fun emit(v: Float) {
            _last.value = v
            trySend(v)
        }
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (test == null && !covered) emit(event.values[0])
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        lightSensor?.let { sensors?.registerListener(listener, it, SensorManager.SENSOR_DELAY_NORMAL) }
        val control = launch {
            combine(testLux, covered()) { t, c -> t to c }.distinctUntilChanged().collect { (t, c) ->
                test = t
                covered = c
                if (t != null) emit(t)
            }
        }
        awaitClose {
            control.cancel()
            sensors?.unregisterListener(listener)
        }
    }

    /** Whether something is right in front of the phone; false without a proximity sensor. */
    private fun covered(): Flow<Boolean> {
        val sensor = proximitySensor ?: return flowOf(false)
        return callbackFlow {
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    trySend(event.values[0] < sensor.maximumRange.coerceAtMost(5f))
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }
            sensors?.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL)
            send(false)
            awaitClose { sensors?.unregisterListener(listener) }
        }.distinctUntilChanged()
    }
}
