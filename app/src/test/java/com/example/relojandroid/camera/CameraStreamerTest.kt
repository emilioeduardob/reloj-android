package com.example.relojandroid.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
}
