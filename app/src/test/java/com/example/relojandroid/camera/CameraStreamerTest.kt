package com.example.relojandroid.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Size
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CameraStreamerTest {

    @Test
    fun parseResolutionFallsBackOnInvalidInput() {
        assertEquals(640, CameraStreamer.parseResolution("garbage").width)
        assertEquals(1280, CameraStreamer.parseResolution("1280x720").width)
        assertEquals(720, CameraStreamer.parseResolution("1280x720").height)
    }

    @Test
    fun encodeJpegRotatesDimensions() {
        val bitmap = Bitmap.createBitmap(40, 20, Bitmap.Config.ARGB_8888)
        val jpeg = CameraStreamer.encodeJpeg(bitmap, rotationDegrees = 90, mirror = true, quality = 70)
        val decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        assertEquals(20, decoded.width)
        assertEquals(40, decoded.height)
    }

    @Test
    fun encodeJpegKeepsDimensionsWithoutRotation() {
        val bitmap = Bitmap.createBitmap(40, 20, Bitmap.Config.ARGB_8888)
        val jpeg = CameraStreamer.encodeJpeg(bitmap, rotationDegrees = 0, mirror = false, quality = 70)
        val decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        assertEquals(40, decoded.width)
        assertEquals(20, decoded.height)
    }

    @Test
    fun filterResolutionsKeepsSupportedRatiosUnderTheCapAndSortsDescending() {
        val sizes = listOf(
            Size(2560, 1920), Size(640, 480), Size(1920, 1080), Size(1280, 720),
            Size(1920, 1440), Size(640, 480), Size(1600, 720), Size(1072, 1072), Size(352, 288), Size(960, 720)
        )
        assertEquals(
            listOf("1280x720", "960x720", "640x480"),
            CameraStreamer.filterResolutions(sizes)
        )
    }

    @Test
    fun filterResolutionsReturnsEmptyWhenNoSizes() {
        assertEquals(emptyList<String>(), CameraStreamer.filterResolutions(emptyList()))
    }

    @Test
    fun thermalPauseHasHysteresis() {
        assertEquals(false, CameraStreamer.nextThermalPaused(false, 41.9f))
        assertEquals(true, CameraStreamer.nextThermalPaused(false, 42f))
        assertEquals(true, CameraStreamer.nextThermalPaused(true, 41f))
        assertEquals(false, CameraStreamer.nextThermalPaused(true, 40f))
    }
}
