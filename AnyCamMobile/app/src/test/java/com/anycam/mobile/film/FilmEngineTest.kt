package com.anycam.mobile.film

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.pow

class FilmEngineTest {
    @Test
    fun halfConversionCoversNormalSubnormalAndSpecialValues() {
        assertEquals(0f, FilmEngine.halfToFloat(0x0000), 0f)
        assertEquals(1f, FilmEngine.halfToFloat(0x3c00), 0f)
        assertEquals(-2f, FilmEngine.halfToFloat(0xc000), 0f)
        assertEquals(0.5f, FilmEngine.halfToFloat(0x3800), 0f)
        assertEquals(5.9604645e-8f, FilmEngine.halfToFloat(0x0001), 0f)
        assertEquals(0.000060975552f, FilmEngine.halfToFloat(0x03ff), 0f)
        assertEquals(Float.POSITIVE_INFINITY, FilmEngine.halfToFloat(0x7c00), 0f)
        assertTrue(FilmEngine.halfToFloat(0x7e00).isNaN())
        assertEquals(0x80000000.toInt(), FilmEngine.halfToFloat(0x8000).toBits())
    }

    @Test
    fun sceneToAxisMatchesLowPowerAndHighLogBranches() {
        assertEquals(0f, FilmEngine.sceneToAxis(-1f), 0f)
        assertEquals(0f, FilmEngine.sceneToAxis(0f), 0f)
        assertEquals(0.8f, FilmEngine.sceneToAxis(2.88f), 1e-6f)
        assertEquals(
            0.4f,
            FilmEngine.sceneToAxis(2.88f * 0.5f.pow(1.8f)),
            1e-6f,
        )
        assertEquals(
            0.8f + 0.2f / 7f,
            FilmEngine.sceneToAxis(2.88f * 2f),
            1e-6f,
        )
        assertEquals(1f, FilmEngine.sceneToAxis(2.88f * 128f), 1e-6f)
        assertEquals(1f, FilmEngine.sceneToAxis(1e6f), 0f)
    }

    @Test
    fun decoderAndSamplerUseBgrVertexOrderAndTrilinearInterpolation() {
        val lut = FilmEngine.decodeLut(linearLut(), "unit")
        assertEquals(33, lut.gridN)
        assertEquals(0.25f, lut.grainStrength, 0f)
        assertEquals(0.5f, lut.halationStrength, 0f)
        assertEquals(33 * 33 * 33 * 3, lut.values.size)

        val out = FloatArray(3)
        FilmEngine.sampleLut(lut, 0.3f, 0.4f, 0.7f, out)
        assertArrayEquals(floatArrayOf(0.3f, 0.4f, 0.7f), out, 2e-6f)

        FilmEngine.sampleLut(lut, -1f, 2f, 0.5f, out)
        assertArrayEquals(floatArrayOf(0f, 1f, 0.5f), out, 0f)

        FilmEngine.sampleLut(lut, 1f, 1f, 1f, out)
        assertArrayEquals(floatArrayOf(1f, 1f, 1f), out, 0f)
    }

    @Test
    fun decoderRejectsBadMagicMismatchedIdAndWrongLength() {
        val bytes = linearLut()
        val badMagic = bytes.copyOf().also { it[0] = 0 }
        assertThrows(IOException::class.java) { FilmEngine.decodeLut(badMagic, "unit") }
        assertThrows(IOException::class.java) { FilmEngine.decodeLut(bytes, "other") }
        assertThrows(IOException::class.java) {
            FilmEngine.decodeLut(bytes.copyOf(bytes.size - 1), "unit")
        }
        assertThrows(IOException::class.java) {
            FilmEngine.decodeLut(bytes + byteArrayOf(0), "unit")
        }
    }

    @Test
    fun renderProducesReferenceRgb16AndSerializesParallelRows() {
        val values = FloatArray(33 * 33 * 33 * 3)
        for (i in values.indices step 3) {
            values[i] = 0.5f
            values[i + 1] = 0.25f
            values[i + 2] = 0.75f
        }
        val lut = FilmLut(33, values, 0f, 0f)
        val expected = intArrayOf(40576, 13318, 55178) // Computed with upstream NumPy matrices.
        val width = 500
        val height = 500 // Crosses the 250,000-pixel parallel-rendering threshold.
        val caller = Thread.currentThread()
        var nextY = 0

        withCachedLut("test-constant", lut) {
            FilmEngine.renderSdrRows16(
                ShortArray(width * height * 3), width, height, null, "test-constant",
            ) { y, row ->
                assertTrue(Thread.currentThread() === caller)
                assertEquals(nextY, y)
                assertEquals(width * 3, row.size)
                for (channel in 0..2) {
                    val actualFirst = row[channel].toInt() and 0xffff
                    val actualLast = row[row.size - 3 + channel].toInt() and 0xffff
                    assertTrue(abs(actualFirst - expected[channel]) <= 2)
                    assertTrue(abs(actualLast - expected[channel]) <= 2)
                }
                nextY++
            }
        }
        assertEquals(height, nextY)
    }

    private fun withCachedLut(id: String, lut: FilmLut, block: () -> Unit) {
        val field = FilmEngine::class.java.getDeclaredField("luts")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val cache = field.get(FilmEngine) as LinkedHashMap<String, FilmLut>
        val previous = cache.put(id, lut)
        try {
            block()
        } finally {
            if (previous == null) cache.remove(id) else cache[id] = previous
        }
    }

    /** A linear RGB lattice makes interpolation and [b][g][r][RGB] ordering directly observable. */
    private fun linearLut(): ByteArray {
        val id = "unit".toByteArray(Charsets.UTF_8)
        val valueCount = 33 * 33 * 33 * 3
        val bytes = ByteArray(22 + id.size + valueCount * 2)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put(byteArrayOf(0x41, 0x43, 0x46, 0x4c, 0x55, 0x54, 0x30, 0x31))
        buffer.putInt(33)
        buffer.putShort(id.size.toShort())
        buffer.put(id)
        buffer.putFloat(0.25f)
        buffer.putFloat(0.5f)
        for (b in 0 until 33) {
            for (g in 0 until 33) {
                for (r in 0 until 33) {
                    putExactHalf(buffer, r / 32f)
                    putExactHalf(buffer, g / 32f)
                    putExactHalf(buffer, b / 32f)
                }
            }
        }
        return bytes
    }

    private fun putExactHalf(buffer: ByteBuffer, value: Float) {
        if (value == 0f) {
            buffer.putShort(0)
            return
        }
        val bits = value.toBits()
        val exponent = ((bits ushr 23) and 0xff) - 127 + 15
        val mantissa = (bits and 0x7fffff) ushr 13
        buffer.putShort(((exponent shl 10) or mantissa).toShort())
    }
}
