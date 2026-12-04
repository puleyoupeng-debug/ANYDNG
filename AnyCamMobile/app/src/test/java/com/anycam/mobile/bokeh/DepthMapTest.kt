package com.anycam.mobile.bokeh

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DepthMapTest {
    @Test
    fun readsNpyV1LittleEndianFloat32() {
        val map = DepthMap.readNpy(npy(1, "<f4", 2, 3,
            doubleArrayOf(0.5, 1.0, 2.5, 4.0, 8.0, 16.0)))
        assertEquals(3, map.width)
        assertEquals(2, map.height)
        assertArrayEquals(floatArrayOf(0.5f, 1f, 2.5f, 4f, 8f, 16f), map.values, 0f)
    }

    @Test
    fun readsNpyV2Float64AndRejectsInvalidDepth() {
        val map = DepthMap.readNpy(npy(2, "<f8", 1, 2, doubleArrayOf(0.75, 9.25)))
        assertArrayEquals(floatArrayOf(0.75f, 9.25f), map.values, 0f)
        assertThrows(IllegalArgumentException::class.java) {
            DepthMap.readNpy(npy(1, "<f4", 1, 1, doubleArrayOf(Double.NaN)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            DepthMap.readNpy(npy(1, "<i4", 1, 1, doubleArrayOf(1.0)))
        }
    }

    @Test
    fun grayscaleUsesUnsignedLinearMetricMapping() {
        val map = DepthMap.fromGray8(3, 1, byteArrayOf(0, 127, -1), nearM = 1f, farM = 3f)
        assertArrayEquals(floatArrayOf(1f, 1f + 2f * 127f / 255f, 3f), map.values, 1e-6f)
        assertThrows(IllegalArgumentException::class.java) {
            DepthMap.fromGray8(1, 1, ByteArray(1), nearM = 2f, farM = 1f)
        }
    }

    @Test
    fun planeAndResampleValidateDimensionsAndPreserveMetricValues() {
        val plane = DepthMap.plane(4, 3)
        assertArrayEquals(FloatArray(12) { 1f }, plane.values, 0f)
        val average = DepthMap(2, 2, floatArrayOf(1f, 2f, 3f, 4f)).resample(1, 1)
        assertEquals(2.5f, average.values[0], 1e-6f)
        assertThrows(IllegalArgumentException::class.java) { DepthMap.plane(0, 1) }
        assertThrows(IllegalArgumentException::class.java) { DepthMap(1, 1, floatArrayOf(-1f)) }
        assertThrows(IllegalArgumentException::class.java) { plane.resample(-1, 2) }
    }

    private fun npy(
        major: Int,
        descr: String,
        height: Int,
        width: Int,
        values: DoubleArray,
    ): ByteArray {
        val dictionary = "{'descr': '$descr', 'fortran_order': False, " +
            "'shape': ($height, $width), }"
        val start = if (major == 1) 10 else 12
        val padding = (64 - (start + dictionary.length + 1) % 64) % 64
        val header = dictionary + " ".repeat(padding) + "\n"
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x93.toByte(), 'N'.code.toByte(), 'U'.code.toByte(),
            'M'.code.toByte(), 'P'.code.toByte(), 'Y'.code.toByte()))
        out.write(major)
        out.write(0)
        if (major == 1) {
            out.write(header.length and 0xFF)
            out.write((header.length ushr 8) and 0xFF)
        } else {
            for (i in 0 until 4) out.write((header.length ushr (8 * i)) and 0xFF)
        }
        out.write(header.toByteArray(Charsets.US_ASCII))
        val itemSize = if (descr.endsWith("8")) 8 else 4
        val data = ByteBuffer.allocate(values.size * itemSize).order(ByteOrder.LITTLE_ENDIAN)
        for (value in values) {
            if (itemSize == 8) data.putDouble(value) else data.putFloat(value.toFloat())
        }
        out.write(data.array())
        return out.toByteArray()
    }
}
