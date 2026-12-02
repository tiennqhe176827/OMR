package com.example.orm

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer

class CameraScanConfigTest {
    @Test
    fun sampleYPlane_downsamplesCroppedRegionWithRowAndPixelStrides() {
        val rawW = 10
        val rawH = 8
        val pixelStride = 2
        val rowStride = rawW * pixelStride + 3
        val data = ByteArray(rawH * rowStride)
        for (y in 0 until rawH) {
            for (x in 0 until rawW) {
                data[y * rowStride + x * pixelStride] = ((y * 10 + x) and 0xFF).toByte()
            }
        }
        val buf = ByteBuffer.wrap(data)

        // Crop [left=2..8 (w=6), top=1..7 (h=6)], step=2 -> 3x3 output at coords (2,1),(4,1),(6,1), etc.
        val sample = CameraScanConfig.sampleYPlane(
            source = buf,
            rowStride = rowStride,
            pixelStride = pixelStride,
            cropLeft = 2,
            cropTop = 1,
            cropWidth = 6,
            cropHeight = 6,
            step = 2,
        )
        assertEquals(3, sample.width)
        assertEquals(3, sample.height)
        val expected = byteArrayOf(
            12, 14, 16,
            32, 34, 36,
            52, 54, 56,
        )
        assertArrayEquals(expected, sample.bytes)
    }

    @Test
    fun sampleYPlane_fullResolutionPreservesEveryPixel() {
        val rawW = 6
        val rawH = 4
        val rowStride = 8
        val data = ByteArray(rawH * rowStride)
        for (y in 0 until rawH) {
            for (x in 0 until rawW) {
                data[y * rowStride + x] = (y * 10 + x).toByte()
            }
        }
        val sample = CameraScanConfig.sampleYPlane(
            source = ByteBuffer.wrap(data),
            rowStride = rowStride,
            pixelStride = 1,
            cropLeft = 1,
            cropTop = 1,
            cropWidth = 4,
            cropHeight = 2,
            step = 1,
        )
        assertEquals(4, sample.width)
        assertEquals(2, sample.height)
        assertArrayEquals(byteArrayOf(11, 12, 13, 14, 21, 22, 23, 24), sample.bytes)
    }
}
