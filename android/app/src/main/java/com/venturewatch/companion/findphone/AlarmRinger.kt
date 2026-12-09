package com.venturewatch.companion.findphone

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * Rings on the alarm stream at full volume (which also sounds when the phone is on silent or
 * vibrate), with the phone's alarm sound on a loop, and vibrates. The alarm volume the user had
 * is put back on [stop]. Do Not Disturb set to "Total silence" still mutes alarms: nothing an
 * app can do about that without Do Not Disturb access.
 */
class AlarmRinger(private val context: Context) : Ringer {
    private val audio = context.getSystemService(AudioManager::class.java)
    private var savedVolume: Int? = null
    private var player: MediaPlayer? = null
    private var tone: ToneGenerator? = null
    private var vibrator: Vibrator? = null

    override fun start() {
        val stream = AudioManager.STREAM_ALARM
        savedVolume = audio.getStreamVolume(stream)
        audio.setStreamVolume(stream, audio.getStreamMaxVolume(stream), 0)
        player = runCatching { alarmSound() }.getOrNull()
        if (player == null) {
            // No alarm sound on this phone: a plain tone, also on the alarm stream.
            tone =
                ToneGenerator(stream, ToneGenerator.MAX_VOLUME).also { it.startTone(ToneGenerator.TONE_SUP_RINGTONE) }
        }
        vibrate()
    }

    private fun alarmSound(): MediaPlayer? {
        val uri = RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_RINGTONE)
            ?: return null
        return MediaPlayer().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            setDataSource(context, uri)
            isLooping = true
            prepare()
            start()
        }
    }

    private fun vibrate() {
        val v = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Vibrator::class.java)
        } ?: return
        if (!v.hasVibrator()) return
        val pattern = VibrationEffect.createWaveform(longArrayOf(0, 800, 600), 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            v.vibrate(pattern, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
        } else {
            @Suppress("DEPRECATION")
            v.vibrate(pattern)
        }
        vibrator = v
    }

    override fun stop() {
        player?.runCatching {
            stop()
            release()
        }
        player = null
        tone?.runCatching {
            stopTone()
            release()
        }
        tone = null
        vibrator?.cancel()
        vibrator = null
        savedVolume?.let { runCatching { audio.setStreamVolume(AudioManager.STREAM_ALARM, it, 0) } }
        savedVolume = null
    }
}
