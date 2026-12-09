package com.venturewatch.companion.media

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import androidx.core.app.NotificationManagerCompat
import androidx.core.graphics.scale
import com.venturewatch.protocol.Media
import com.venturewatch.protocol.MediaOp
import com.venturewatch.protocol.Queue
import com.venturewatch.protocol.QueueEntry
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Follows the phone's media sessions for the watch's Music app. Reading them needs notification
 * access ([MediaListenerService]); without it the buttons still work, as media keys and the media
 * volume. All session and audio calls run on the main thread.
 */
class MediaBridge(
    private val context: Context,
    private val scope: CoroutineScope,
    private val log: (String) -> Unit = {}
) : PhoneMedia {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val sessions = context.getSystemService(MediaSessionManager::class.java)
    private val listenerComponent = ComponentName(context, MediaListenerService::class.java)
    private val main = Handler(Looper.getMainLooper())

    private val _access = MutableStateFlow(false)
    override val access: StateFlow<Boolean> = _access.asStateFlow()

    private val _changes = MutableStateFlow(0)
    override val changes: StateFlow<Int> = _changes.asStateFlow()

    @Volatile private var controller: MediaController? = null
    private var listening = false
    private var sent: Media? = null
    private var sentAtMs = 0L

    @Volatile private var artBitmap: Bitmap? = null
    private var artKey: String? = null

    private val sessionsChanged = MediaSessionManager.OnActiveSessionsChangedListener { list -> pick(list.orEmpty()) }

    private val callback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) = repick()
        override fun onMetadataChanged(metadata: MediaMetadata?) = changed()
        override fun onAudioInfoChanged(info: MediaController.PlaybackInfo) = changed()
        override fun onSessionDestroyed() = repick()
    }

    private val volumeObserver = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) = changed()
    }

    fun start() {
        main.post {
            context.contentResolver.registerContentObserver(Settings.System.CONTENT_URI, true, volumeObserver)
            refreshAccess()
        }
        // Notification access can be granted or taken away in system settings at any time.
        scope.launch {
            while (true) {
                delay(ACCESS_CHECK_MS)
                withContext(Dispatchers.Main) { refreshAccess() }
            }
        }
    }

    /** Checks notification access again (the listener connected, or the app came back to the front). */
    fun refreshAccess() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { refreshAccess() }
            return
        }
        val allowed = context.packageName in NotificationManagerCompat.getEnabledListenerPackages(context)
        if (allowed && !listening) {
            try {
                sessions.addOnActiveSessionsChangedListener(sessionsChanged, listenerComponent, main)
                listening = true
                log("music: following media sessions")
                pick(sessions.getActiveSessions(listenerComponent))
            } catch (e: SecurityException) {
                log("music: no access to media sessions (${e.message})")
            }
        } else if (!allowed && listening) {
            sessions.removeOnActiveSessionsChangedListener(sessionsChanged)
            listening = false
            pick(emptyList())
            log("music: notification access was turned off")
        }
        _access.value = listening
        changed()
    }

    private fun repick() {
        if (!listening) return changed()
        val list = try {
            sessions.getActiveSessions(listenerComponent)
        } catch (_: SecurityException) {
            emptyList()
        }
        pick(list)
    }

    /** Follows the session that is playing, else the most recent one with a song loaded. */
    private fun pick(list: List<MediaController>) {
        val chosen = list.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: list.firstOrNull { it.metadata != null && it.playbackState?.state !in IDLE_STATES }
            ?: list.firstOrNull()
        val old = controller
        if (chosen?.sessionToken != old?.sessionToken) {
            old?.unregisterCallback(callback)
            chosen?.registerCallback(callback, main)
            controller = chosen
            log("music: following ${chosen?.packageName ?: "nothing"}")
        }
        changed()
    }

    /** Bumps [changes] when the watch would see something new. Main thread. */
    private fun changed() {
        val m = now()
        val nowMs = SystemClock.elapsedRealtime()
        if (NowPlaying.differs(sent, sentAtMs, m, nowMs)) {
            sent = m
            sentAtMs = nowMs
            _changes.value++
        }
    }

    override fun now(): Media =
        NowPlaying.message(_access.value, controller?.let(::snapshot), volume(), SystemClock.elapsedRealtime())

    private fun snapshot(c: MediaController): PlayerSnapshot {
        val meta = c.metadata
        val state = c.playbackState
        val playing = state?.state == PlaybackState.STATE_PLAYING || state?.state == PlaybackState.STATE_BUFFERING
        val bitmap = meta?.let {
            it.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: it.getBitmap(MediaMetadata.METADATA_KEY_ART)
                ?: it.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        }
        if (bitmap !== artBitmap) {
            artBitmap = bitmap
            artKey = bitmap?.let(::keyOf)
        }
        return PlayerSnapshot(
            app = appName(c.packageName),
            title = meta?.text(
                MediaMetadata.METADATA_KEY_TITLE
            ) ?: meta?.text(MediaMetadata.METADATA_KEY_DISPLAY_TITLE),
            artist = meta?.text(MediaMetadata.METADATA_KEY_ARTIST)
                ?: meta?.text(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                ?: meta?.text(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE),
            album = meta?.text(MediaMetadata.METADATA_KEY_ALBUM),
            playing = playing,
            positionMs = state?.position?.takeIf { it >= 0 },
            positionAtMs = state?.lastPositionUpdateTime ?: SystemClock.elapsedRealtime(),
            speed = state?.playbackSpeed?.takeIf { it > 0f } ?: 1f,
            durationMs = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.takeIf { it > 0 },
            artKey = artKey
        )
    }

    private fun MediaMetadata.text(key: String): String? = getText(key)?.toString()?.trim()?.takeIf { it.isNotEmpty() }

    private val appNames = mutableMapOf<String, String>()

    private fun appName(pkg: String): String = appNames.getOrPut(pkg) {
        try {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (_: PackageManager.NameNotFoundException) {
            // Package visibility can hide it: "com.spotify.music" → "Spotify".
            val parts = pkg.split('.')
            (if (parts.size > 1) parts[1] else parts[0]).replaceFirstChar { it.uppercase() }
        }
    }

    private fun isRemote(c: MediaController?) =
        c?.playbackInfo?.playbackType == MediaController.PlaybackInfo.PLAYBACK_TYPE_REMOTE

    private fun volume(): VolumeSnapshot {
        val c = controller
        if (isRemote(c)) {
            val info = c!!.playbackInfo
            val pct = NowPlaying.percent(info.currentVolume, info.maxVolume)
            return VolumeSnapshot(pct, muted = pct == 0)
        }
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val pct = NowPlaying.percent(audio.getStreamVolume(AudioManager.STREAM_MUSIC), max)
        return VolumeSnapshot(pct, muted = audio.isStreamMute(AudioManager.STREAM_MUSIC))
    }

    override suspend fun queue(): Queue = withContext(Dispatchers.Main) {
        val c = controller ?: return@withContext Queue(0, emptyList())
        val items = c.queue.orEmpty().map {
            val d = it.description
            QueueEntry(
                qid = it.queueId,
                title = d.title?.toString()?.trim().orEmpty().ifEmpty { "(no title)" },
                artist = d.subtitle?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() }
            )
        }
        val active = c.playbackState?.activeQueueItemId?.takeIf { it != MediaSession.QueueItem.UNKNOWN_ID.toLong() }
        NowPlaying.queueWindow(items, active)
    }

    override suspend fun command(op: MediaOp, qid: Long?): Boolean = withContext(Dispatchers.Main) {
        val ok = try {
            run(op, qid)
        } catch (e: RuntimeException) {
            log("music: ${op.name.lowercase()} failed: ${e.message}")
            false
        }
        changed()
        // Players and the volume settle a moment later; their callbacks usually say so too.
        scope.launch {
            delay(SETTLE_MS)
            withContext(Dispatchers.Main) { changed() }
        }
        ok
    }

    /** Throws when it can't be done; false when there was nothing to do it to. */
    private fun run(op: MediaOp, qid: Long?): Boolean {
        val c = controller
        when (op) {
            // Play, pause and skip go out as media keys, like a headset's buttons: Android sends
            // them to the app that played last and lets it start playing from the background.
            // Calling the session's transport controls from here does not: a paused player whose
            // service has stopped may not restart it (Android 12+), so it starts and stops at once.
            MediaOp.Toggle -> key(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)

            MediaOp.Queue -> Unit

            // TVs only; the codec refuses it in media_cmd.
            MediaOp.Power -> return false

            // Only the session can do this. It is playing or was just playing, so it can start.
            MediaOp.PlayItem -> {
                val session = c ?: return false
                session.transportControls.skipToQueueItem(qid ?: return false)
                if (session.playbackState?.state != PlaybackState.STATE_PLAYING) {
                    key(KeyEvent.KEYCODE_MEDIA_PLAY)
                }
            }

            MediaOp.Next -> key(KeyEvent.KEYCODE_MEDIA_NEXT)

            MediaOp.Prev -> key(KeyEvent.KEYCODE_MEDIA_PREVIOUS)

            MediaOp.VolumeUp -> {
                if (volume().muted) adjust(c, AudioManager.ADJUST_UNMUTE)
                adjust(c, AudioManager.ADJUST_RAISE)
            }

            MediaOp.VolumeDown -> adjust(c, AudioManager.ADJUST_LOWER)

            MediaOp.Mute -> adjust(c, if (volume().muted) AudioManager.ADJUST_UNMUTE else AudioManager.ADJUST_MUTE)
        }
        return true
    }

    private fun adjust(c: MediaController?, direction: Int) {
        if (isRemote(c)) {
            // A cast device has no mute of its own here: mute means volume 0.
            val d = if (direction == AudioManager.ADJUST_MUTE) AudioManager.ADJUST_TOGGLE_MUTE else direction
            c!!.adjustVolume(d, 0)
        } else {
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0)
        }
    }

    private fun key(code: Int) {
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    override suspend fun artwork(): ByteArray? {
        val bitmap = artBitmap ?: return null
        return withContext(Dispatchers.Default) {
            val side = maxOf(bitmap.width, bitmap.height)
            val small = if (side > ART_SIDE) {
                bitmap.scale(bitmap.width * ART_SIDE / side, bitmap.height * ART_SIDE / side)
            } else {
                bitmap
            }
            ByteArrayOutputStream().use {
                small.compress(Bitmap.CompressFormat.PNG, 100, it)
                it.toByteArray()
            }
        }
    }

    companion object {
        private const val ACCESS_CHECK_MS = 5_000L

        /** Sessions with nothing going on: shown only when there is no other. */
        private val IDLE_STATES = setOf(
            null,
            PlaybackState.STATE_NONE,
            PlaybackState.STATE_STOPPED,
            PlaybackState.STATE_ERROR
        )
        private const val SETTLE_MS = 400L

        /** The art is sent no bigger than this; the watch asks for less. */
        private const val ART_SIDE = 240

        /** A short key that changes with the picture: a hash of a tiny copy of it. */
        fun keyOf(bitmap: Bitmap): String {
            val tiny = bitmap.scale(8, 8)
            val px = IntArray(64)
            tiny.getPixels(px, 0, 8, 0, 0, 8, 8)
            val h = px.fold(bitmap.width * 31 + bitmap.height) { acc, p -> acc * 31 + p }
            return Integer.toHexString(h)
        }
    }
}
