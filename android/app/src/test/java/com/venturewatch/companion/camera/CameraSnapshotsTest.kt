package com.venturewatch.companion.camera

import com.venturewatch.protocol.Ack
import com.venturewatch.protocol.CameraImage
import com.venturewatch.protocol.CameraInfo
import com.venturewatch.protocol.Media
import com.venturewatch.protocol.SnapRequest
import com.venturewatch.transport.SendResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraSnapshotsTest {
    private val front = CameraInfo("camera.front", "Front")
    private val acks = mutableListOf<Triple<String, Boolean, String?>>()
    private val sent = mutableListOf<CameraImage>()

    private fun TestScope.snapshots(
        ha: Boolean = true,
        fetch: suspend (String) -> ByteArray? = { ByteArray(100) },
        fit: (ByteArray, Int, Int, Int) -> ByteArray? = { _, _, _, _ -> ByteArray(5_000) { it.toByte() } },
        artwork: (suspend () -> ByteArray?)? = null,
        playerArt: suspend (String) -> ByteArray? = { null }
    ) = CameraSnapshots(
        this,
        cameras = { listOf(front) },
        haConnected = { ha },
        fetch = fetch,
        fit = fit,
        respond = { req, ok, err -> acks += Triple(req.eid, ok, err) },
        send = {
            sent += it
            SendResult.Ok
        },
        clockMs = { 1_765_200_000_000 },
        artwork = artwork,
        isPlayer = { it == "media_player.shield" },
        playerArt = playerArt
    )

    @Test
    fun sendsThePictureInPartsAfterTheAck() = runTest {
        snapshots().handle(SnapRequest(1, "camera.front", 112, 63))
        advanceUntilIdle()
        assertEquals(listOf(Triple("camera.front", true, null)), acks)
        assertEquals(3, sent.size) // 5000 bytes = 6668 base64 characters
        assertEquals(listOf(0, 1, 2), sent.map { it.part })
        assertTrue(sent.all { it.parts == 3 && it.w == 112 && it.h == 63 && it.ts == 1_765_200_000L })
    }

    @Test
    fun refusesUnknownCamerasAndOfflineHomeAssistant() = runTest {
        snapshots().handle(SnapRequest(1, "camera.garage", 112, 63))
        snapshots(ha = false).handle(SnapRequest(2, "camera.front", 112, 63))
        advanceUntilIdle()
        assertEquals(
            listOf(
                Triple("camera.garage", false, Ack.ERR_UNKNOWN_ENTITY),
                Triple("camera.front", false, Ack.ERR_HA_OFFLINE)
            ),
            acks
        )
        assertEquals(emptyList<CameraImage>(), sent)
    }

    @Test
    fun noPictureIsReportedToTheWatch() = runTest {
        snapshots(fetch = { null }).handle(SnapRequest(1, "camera.front", 240, 240))
        snapshots(fit = { _, _, _, _ -> null }).handle(SnapRequest(2, "camera.front", 240, 240))
        advanceUntilIdle()
        assertEquals(2, sent.size)
        assertTrue(sent.all { it.parts == 0 && it.err == Ack.ERR_FAILED })
    }

    @Test
    fun albumArtComesFromThePhoneNotHomeAssistant() = runTest {
        // Home Assistant offline and "media" is no camera: the art is still sent.
        snapshots(ha = false, artwork = { ByteArray(10) }).handle(SnapRequest(1, Media.ART_EID, 96, 96))
        snapshots(ha = false, artwork = { null }).handle(SnapRequest(2, Media.ART_EID, 96, 96))
        // Without an art source "media" is an unknown camera.
        snapshots().handle(SnapRequest(3, Media.ART_EID, 96, 96))
        advanceUntilIdle()
        assertEquals(
            listOf(
                Triple(Media.ART_EID, true, null),
                Triple(Media.ART_EID, true, null),
                Triple(Media.ART_EID, false, Ack.ERR_UNKNOWN_ENTITY)
            ),
            acks
        )
        assertEquals(listOf(3, 3, 3, 0), sent.map { it.parts })
        assertEquals(Ack.ERR_FAILED, sent.last().err)
    }

    @Test
    fun aTvPictureComesFromItsPlayer() = runTest {
        val asked = mutableListOf<String>()
        snapshots(playerArt = {
            asked += it
            ByteArray(10)
        }).handle(SnapRequest(1, "media_player.shield", 96, 96))
        // Home Assistant offline: refused, like a camera.
        snapshots(ha = false).handle(SnapRequest(2, "media_player.shield", 96, 96))
        // A player the watch doesn't show is unknown.
        snapshots().handle(SnapRequest(3, "media_player.other", 96, 96))
        advanceUntilIdle()
        assertEquals(listOf("media_player.shield"), asked)
        assertEquals(
            listOf(
                Triple("media_player.shield", true, null),
                Triple("media_player.shield", false, Ack.ERR_HA_OFFLINE),
                Triple("media_player.other", false, Ack.ERR_UNKNOWN_ENTITY)
            ),
            acks
        )
        assertEquals(listOf(3, 3, 3), sent.map { it.parts }) // one picture in 3 parts
    }
}
