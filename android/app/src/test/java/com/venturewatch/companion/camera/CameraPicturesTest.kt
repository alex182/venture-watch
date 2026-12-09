package com.venturewatch.companion.camera

import org.junit.Assert.assertEquals
import org.junit.Test

class CameraPicturesTest {
    @Test
    fun wideCameraIsCroppedAtTheSides() {
        // 1920x1080 to a square: keep the middle 1080x1080.
        assertEquals(Crop(420, 0, 1080, 1080), CameraPictures.cropToFill(1920, 1080, 240, 240))
        // Same aspect: nothing is cut.
        assertEquals(Crop(0, 0, 1920, 1080), CameraPictures.cropToFill(1920, 1080, 112, 63))
    }

    @Test
    fun tallCameraIsCroppedTopAndBottom() {
        // A doorbell, 3:4, to 16:9: keep a band in the middle.
        assertEquals(Crop(0, 370, 960, 540), CameraPictures.cropToFill(960, 1280, 112, 63))
    }

    @Test
    fun decodesSmallerButNeverBelowWhatIsNeeded() {
        assertEquals(4, CameraPictures.sampleSize(1920, 1080, 240, 240))
        assertEquals(8, CameraPictures.sampleSize(3840, 2160, 240, 240))
        assertEquals(1, CameraPictures.sampleSize(320, 240, 240, 240))
        assertEquals(16, CameraPictures.sampleSize(1920, 1080, 112, 63))
    }
}
