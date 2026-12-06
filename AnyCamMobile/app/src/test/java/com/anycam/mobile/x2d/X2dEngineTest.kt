package com.anycam.mobile.x2d

import com.anycam.mobile.color.RowSink
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File

class X2dEngineTest {

    @Test
    fun realAssetDecodesWithExpectedAnchorsAndFiniteCurves() {
        assertEquals(105, asset.gw)
        assertEquals(89, asset.gh)
        assertEquals(-20.0f, asset.cbStart, 0.0f)
        assertEquals(-32.0f, asset.crStart, 0.0f)
        assertEquals(32.0f, asset.divFactor, 0.0f)
        assertEquals(10000.0f, asset.matMax, 0.0f)
        assertEquals(10000.0f, asset.tblMax, 0.0f)
        assertEquals(2.5808401f, asset.kStd, 1e-6f)
        assertEquals(1.5250924f, asset.kOld, 1e-6f)
        assertEquals(3.7726312f, asset.kRep, 1e-6f)
        assertArrayEquals(floatArrayOf(2400f, 3050f, 5550f, 9100f), asset.matrices.map { it.temp }.toFloatArray(), 0f)
        assertArrayEquals(floatArrayOf(3050f, 5550f, 9100f), asset.tables.map { it.temp }.toFloatArray(), 0f)
        assertArrayEquals(floatArrayOf(3050f, 5550f, 9100f), asset.reproTables.map { it.temp }.toFloatArray(), 0f)
        assertArrayEquals(
            doubleArrayOf(
                1.9110323190689087, 0.22372500598430634, -1.802956103347242e-05,
                0.7491632699966431, 0.9437398314476013, -0.4219368100166321,
                0.12405835092067719, -0.22005249559879303, 1.8054653406143188,
            ),
            asset.phocusCamToXyz,
            1e-7,
        )
        assertFinite(asset.hdrStd)
        assertFinite(asset.hdrOld)
        assertFinite(asset.hdrRep)
        assertFinite(asset.lightenGrad)
        for (i in 0 until 65536) assertEquals(i / 65535.0f, asset.hdrRep[i], 0.0f)
        for (table in asset.tables + asset.reproTables) {
            assertEquals(asset.gw * asset.gh * 2, table.values.size)
            assertFinite(table.values)
        }
    }

    @Test
    fun allSixSdrLooksHandleBlackColourAndNearNeutralSamples() {
        val width = 12
        val height = 2
        val input = samples(width, height)
        for (look in LOOKS) {
            val rows = renderSdr(input, width, height, look, 5500f)
            assertEquals(height, rows.size)
            assertBlack(rows[0])
            assertTrue("Empty $look rendering", rows.flatten().any { it != 0.toShort() })
            assertUnsignedRange(rows)
        }
    }

    @Test
    fun neutralGreyStaysNearlyNeutralAcrossLooksAndCcts() {
        val width = 4
        val input = ShortArray(width * 3)
        setPixel(input, 0, 0, 0, 0)
        setPixel(input, 1, 1000, 1000, 1000)
        setPixel(input, 2, 11796, 11796, 11796)
        setPixel(input, 3, 65535, 65535, 65535)
        for (look in LOOKS) {
            val rows = renderSdr(input, width, 1, look, 6500f)
            for (pixel in 1 until width) {
                val at = pixel * 3
                val r = rows[0][at].toInt() and 0xFFFF
                val g = rows[0][at + 1].toInt() and 0xFFFF
                val b = rows[0][at + 2].toInt() and 0xFFFF
                val spread = maxOf(r, g, b) - minOf(r, g, b)
                assertTrue("$look grey $pixel has channel spread $spread", spread <= 384)
            }
        }
        for (cct in floatArrayOf(2000f, 2856f, 5500f, 6500f, 10000f, 20000f)) {
            val rows = renderSdr(input, width, 1, "standard", cct)
            assertBlack(rows[0])
            assertUnsignedRange(rows)
        }
    }

    @Test
    fun allSixHlgLooksSupportLinearStrengthAndEndpoints() {
        val width = 12
        val height = 2
        val input = samples(width, height)
        var neutralReference: ShortArray? = null
        for (look in LOOKS) {
            val neutral = flatten(renderHlg(input, width, height, look, 5500f, 0.0f))
            assertBlack(neutral, 0)
            assertEquals(65535, neutral[3 * 3].toInt() and 0xFFFF)
            assertEquals(65535, neutral[3 * 3 + 1].toInt() and 0xFFFF)
            assertEquals(65535, neutral[3 * 3 + 2].toInt() and 0xFFFF)
            if (neutralReference == null) neutralReference = neutral else assertArrayEquals(neutralReference, neutral)
            for (strength in floatArrayOf(0.5f, 1.0f)) {
                val rows = renderHlg(input, width, height, look, 5500f, strength)
                assertBlack(rows[0])
                assertUnsignedRange(rows)
            }
        }
        val clampedLow = flatten(renderHlg(input, width, height, "standard", 5500f, -2.0f))
        val zero = flatten(renderHlg(input, width, height, "standard", 5500f, 0.0f))
        assertArrayEquals(zero, clampedLow)
        val clampedHigh = flatten(renderHlg(input, width, height, "standard", 5500f, 2.0f))
        val one = flatten(renderHlg(input, width, height, "standard", 5500f, 1.0f))
        assertArrayEquals(one, clampedHigh)
        val error = runCatching {
            renderHlg(input, width, height, "standard", 5500f, Float.NaN)
        }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
    }

    @Test
    fun parallelRowsAreDeliveredInOrderOnCallerThread() {
        val width = 320
        val height = 800
        val input = samples(width, height)
        val rows = renderSdr(input, width, height, "standard", 5500f)
        assertEquals(height, rows.size)
        assertUnsignedRange(rows)
        assertTrue(rows[0].contentEquals(rows[1]).not())
    }

    @Test
    fun decoderRejectsWrongMagic() {
        val bytes = assetFile().readBytes()
        bytes[0] = 0
        val error = runCatching { X2dAssetDecoder.decode(bytes) }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
    }

    private fun renderSdr(
        input: ShortArray,
        width: Int,
        height: Int,
        look: String,
        cct: Float,
    ): List<ShortArray> {
        val caller = Thread.currentThread()
        val rows = ArrayList<ShortArray>(height)
        X2dEngine.renderSdrRows16(
            asset, input, width, height, null, look, cct,
            RowSink { y, row ->
                assertSame(caller, Thread.currentThread())
                assertEquals(rows.size, y)
                rows.add(row.copyOf())
            },
        )
        return rows
    }

    private fun renderHlg(
        input: ShortArray,
        width: Int,
        height: Int,
        look: String,
        cct: Float,
        strength: Float,
    ): List<ShortArray> {
        val caller = Thread.currentThread()
        val rows = ArrayList<ShortArray>(height)
        X2dEngine.renderHlgRows16(
            asset, input, width, height, null, look, cct, strength,
            RowSink { y, row ->
                assertSame(caller, Thread.currentThread())
                assertEquals(rows.size, y)
                rows.add(row.copyOf())
            },
        )
        return rows
    }

    private fun samples(width: Int, height: Int): ShortArray {
        require(width >= 12)
        val input = ShortArray(width * height * 3)
        val fixed = intArrayOf(
            0, 0, 0,
            1000, 1000, 1000,
            11796, 11796, 11796,
            65535, 65535, 65535,
            12000, 11796, 11700,
            60000, 1000, 2000,
            1000, 50000, 3000,
            2000, 3000, 60000,
            120, 130, 110,
            40000, 20000, 5000,
            5000, 20000, 40000,
            32768, 40000, 20000,
        )
        for (i in fixed.indices) input[i] = fixed[i].toShort()
        for (i in fixed.size until input.size) input[i] = ((i * 1543 + i / 3 * 917) and 0xFFFF).toShort()
        return input
    }

    private fun setPixel(input: ShortArray, pixel: Int, r: Int, g: Int, b: Int) {
        input[pixel * 3] = r.toShort()
        input[pixel * 3 + 1] = g.toShort()
        input[pixel * 3 + 2] = b.toShort()
    }

    private fun flatten(rows: List<ShortArray>): ShortArray {
        val result = ShortArray(rows.sumOf { it.size })
        var at = 0
        for (row in rows) {
            row.copyInto(result, at)
            at += row.size
        }
        return result
    }

    private fun assertBlack(row: ShortArray) = assertBlack(row, 0)

    private fun assertBlack(values: ShortArray, pixel: Int) {
        assertEquals(0, values[pixel * 3].toInt() and 0xFFFF)
        assertEquals(0, values[pixel * 3 + 1].toInt() and 0xFFFF)
        assertEquals(0, values[pixel * 3 + 2].toInt() and 0xFFFF)
    }

    private fun assertUnsignedRange(rows: List<ShortArray>) {
        for (row in rows) for (value in row) {
            val unsigned = value.toInt() and 0xFFFF
            assertTrue(unsigned in 0..65535)
        }
    }

    private fun assertFinite(values: FloatArray) {
        for (value in values) assertTrue("Non-finite asset value", value.isFinite())
    }

    companion object {
        private val LOOKS = arrayOf("standard", "saturated", "extra_contrast", "lighten", "old_standard", "reproduction")
        private lateinit var asset: X2dAsset

        @JvmStatic
        @BeforeClass
        fun decodeRealAsset() {
            asset = X2dAssetDecoder.decode(assetFile().readBytes())
        }

        private fun assetFile(): File {
            val relative = "src/main/assets/x2d/hasselblad_x2d.bin"
            val candidates = listOf(File(relative), File("app/$relative"))
            return candidates.firstOrNull { it.isFile }
                ?: throw AssertionError("Cannot locate real X2D asset from ${File("").absolutePath}")
        }
    }
}
