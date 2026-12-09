package com.venturewatch.companion.debug

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaDescription
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * Debug builds only: a pretend player inside the app, for testing the Music app end to end
 * without a real music app. Its buttons are recorded in [ops]. While "playing" it plays
 * silence: Android sends media keys only to a session whose app has played sound.
 */
object DebugMediaSession {
    private var session: MediaSession? = null
    private var silence: AudioTrack? = null
    private var track = 1
    private var playing = false
    private var position = 0L
    private var positionAt = 0L
    val ops = mutableListOf<String>()

    val summary: String
        get() = if (session == null) "none" else "track$track:${if (playing) "playing" else "paused"}"

    fun start(context: Context) = onMain {
        if (session != null) return@onMain
        ops.clear()
        session = MediaSession(context, "VentureDebugPlayer").apply {
            setCallback(
                object : MediaSession.Callback() {
                    override fun onPlay() = record("play") { setPlaying(true) }
                    override fun onPause() = record("pause") { setPlaying(false) }
                    override fun onSkipToNext() = record("next") { setTrack(track + 1) }
                    override fun onSkipToPrevious() = record("prev") { setTrack((track - 1).coerceAtLeast(1)) }
                    override fun onSkipToQueueItem(id: Long) = record("item$id") { setTrack(id.toInt()) }
                },
                Handler(Looper.getMainLooper())
            )
            isActive = true
        }
        track = 1
        position = 30_000
        positionAt = SystemClock.elapsedRealtime()
        setTrack(1, keepPosition = true)
        setPlaying(true)
    }

    fun stop() = onMain {
        session?.release()
        session = null
        silence?.release()
        silence = null
    }

    /** One second of silence on a loop, as media. */
    private fun silence(): AudioTrack {
        silence?.let { return it }
        val rate = 8_000
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(rate * 2)
            .build()
        track.write(ShortArray(rate), 0, rate)
        track.setLoopPoints(0, rate, -1)
        silence = track
        return track
    }

    private fun record(op: String, action: () -> Unit) {
        ops += op
        action()
    }

    private fun setPlaying(on: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (playing) position += now - positionAt
        positionAt = now
        playing = on
        if (session != null) {
            if (on) silence().play() else silence?.pause()
        }
        publishState()
    }

    private fun setTrack(n: Int, keepPosition: Boolean = false) {
        track = n
        if (!keepPosition) {
            position = 0
            positionAt = SystemClock.elapsedRealtime()
        }
        // Five songs, queue id = track number.
        session?.setQueue(
            (1..5).map {
                MediaSession.QueueItem(
                    MediaDescription.Builder().setTitle("Test song number $it").setSubtitle("Test artist").build(),
                    it.toLong()
                )
            }
        )
        session?.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, "Test song number $n with a long title")
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "Test artist")
                .putString(MediaMetadata.METADATA_KEY_ALBUM, "Test album")
                .putLong(MediaMetadata.METADATA_KEY_DURATION, 180_000)
                .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art(n))
                .build()
        )
        publishState()
    }

    private fun publishState() {
        session?.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS
                )
                .setActiveQueueItemId(track.toLong())
                .setState(
                    if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                    position,
                    1f,
                    positionAt
                )
                .build()
        )
    }

    /** A 300x300 cover: four colored squares, a different set per track. */
    private fun art(n: Int): Bitmap {
        val colors = listOf(Color.RED, Color.YELLOW, Color.BLUE, Color.GREEN, Color.MAGENTA)
        val b = Bitmap.createBitmap(300, 300, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val p = Paint()
        for (i in 0 until 4) {
            p.color = colors[(i + n) % colors.size]
            val x = (i % 2) * 150f
            val y = (i / 2) * 150f
            c.drawRect(x, y, x + 150, y + 150, p)
        }
        p.color = Color.WHITE
        p.textSize = 120f
        c.drawText("$n", 110f, 190f, p)
        return b
    }

    private fun onMain(block: () -> Unit) {
        Handler(Looper.getMainLooper()).post(block)
    }
}
