package com.venturewatch.companion.camera

import com.venturewatch.protocol.Ack
import com.venturewatch.protocol.CameraImage
import com.venturewatch.protocol.CameraInfo
import com.venturewatch.protocol.Media
import com.venturewatch.protocol.SnapRequest
import com.venturewatch.transport.SendResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Answers the watch's `snap` requests (docs/protocol.md "snap"): acks at once, then fetches the
 * camera's picture from Home Assistant, fits it to the size asked for, and sends it as `img`
 * parts. One picture at a time, so the parts of two pictures never mix.
 */
class CameraSnapshots(
    private val scope: CoroutineScope,
    private val cameras: () -> List<CameraInfo>,
    private val haConnected: () -> Boolean,
    /** The camera's current picture from Home Assistant, or null. */
    private val fetch: suspend (eid: String) -> ByteArray?,
    /** The picture as a JPEG of exactly w x h, at most maxBytes, or null. */
    private val fit: (picture: ByteArray, w: Int, h: Int, maxBytes: Int) -> ByteArray?,
    private val respond: suspend (SnapRequest, Boolean, String?) -> Unit,
    private val send: suspend (CameraImage) -> SendResult,
    private val clockMs: () -> Long = System::currentTimeMillis,
    /** The album art of what is playing ([Media.ART_EID]), from the phone itself; null: refused. */
    private val artwork: (suspend () -> ByteArray?)? = null,
    /** Whether [eid] is a TV the watch shows: its picture comes from [playerArt]. */
    private val isPlayer: (eid: String) -> Boolean = { false },
    /** The picture of what a TV plays, from Home Assistant, or null. */
    private val playerArt: suspend (eid: String) -> ByteArray? = { null },
    private val log: (String) -> Unit = {}
) {
    private val oneAtATime = Mutex()

    suspend fun handle(req: SnapRequest) {
        if (req.eid == Media.ART_EID && artwork != null) {
            respond(req, true, null)
            scope.launch {
                oneAtATime.withLock { sendPicture(req, artwork) }
            }
            return
        }
        val player = isPlayer(req.eid)
        val cam = cameras().firstOrNull { it.eid == req.eid }
        when {
            cam == null && !player -> return respond(req, false, Ack.ERR_UNKNOWN_ENTITY)
            !haConnected() -> return respond(req, false, Ack.ERR_HA_OFFLINE)
        }
        respond(req, true, null)
        scope.launch {
            oneAtATime.withLock { sendPicture(req) { if (player) playerArt(req.eid) else fetch(req.eid) } }
        }
    }

    private suspend fun sendPicture(req: SnapRequest, source: suspend () -> ByteArray?) {
        val started = clockMs()
        val picture = runCatching { source() }.getOrNull()
        val jpeg = picture?.let { runCatching { fit(it, req.w, req.h, maxBytes(req.w, req.h)) }.getOrNull() }
        val parts = jpeg?.let { CameraImage.split(req.eid, req.w, req.h, started / 1000, it) }
        if (parts == null) {
            log(
                "camera ${req.eid}: no picture (${if (picture == null) if (req.eid == Media.ART_EID || isPlayer(
                        req.eid
                    )
                ) {
                    "no album art"
                } else {
                    "Home Assistant gave none"
                } else {
                    "could not convert it"
                }})"
            )
            send(CameraImage.failed(req.eid, req.w, req.h, Ack.ERR_FAILED))
            return
        }
        for (p in parts) {
            if (send(p) != SendResult.Ok) {
                log("camera ${req.eid}: picture not delivered (part ${p.part + 1} of ${p.parts})")
                return
            }
        }
        log(
            "camera ${req.eid}: ${req.w}x${req.h} picture, ${jpeg.size} bytes in ${parts.size} parts, ${clockMs() - started} ms"
        )
    }

    companion object {
        /** About 0.4 bytes per pixel: a 240x240 picture is at most 23 kB (11 parts); most are 10-15 kB. */
        fun maxBytes(w: Int, h: Int): Int = (w * h * 2 / 5).coerceIn(2_000, 24_000)
    }
}
