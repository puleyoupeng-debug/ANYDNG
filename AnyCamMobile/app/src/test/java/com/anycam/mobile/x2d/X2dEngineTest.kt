package com.anycam.mobile.x2d

import com.anycam.mobile.color.RowSink
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class X2dEngineTest {
    private val asset: X2dAsset by lazy {
        val candidates = listOf(
            File("src/main/assets/x2d/hasselblad_x2d.bin"),
            File("app/src/main/assets/x2d/hasselblad_x2d.bin"),
        )
        val file = candidates.first { it.isFile }
        X2dAssetDecoder.decode(file.readBytes())
    }

    @Test
    fun decodesRealHncsAsset() {
        assertEquals(105, asset.gw)
        assertEquals(89, asset.gh)
        assertTrue(asset.matrices.size >= 2)
        assertTrue(asset.tables.size >= 2)
        assertEquals(65536, asset.hdrStd.size)
    }

    @Test
    fun sdrAndHlgStreamOrderedRowsAndStrengthChangesOutput() {
        val width = 4
        val height = 3
        val rgb = ShortArray(width * height * 3) { (32768).toShort() }
        val neutral = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

        val sdr = renderSdr(rgb, width, height, neutral)
        assertEquals(height, sdr.size)
        sdr.forEach { assertEquals(width * 3, it.size) }

        val hlgFull = renderHlg(rgb, width, height, neutral, 1f)
        val hlgZero = renderHlg(rgb, width, height, neutral, 0f)
        assertEquals(height, hlgFull.size)
        hlgFull.forEach { assertEquals(width * 3, it.size) }
        assertTrue(
            hlgFull.flatMap { it.toList() } != hlgZero.flatMap { it.toList() },
        )
    }

    private fun renderSdr(
        rgb: ShortArray,
        width: Int,
        height: Int,
        neutral: FloatArray,
    ): List<ShortArray> {
        val rows = ArrayList<ShortArray>()
        X2dEngine.renderSdrRows16(
            asset, rgb, width, height, neutral, "standard", 5500f,
            RowSink { y, row ->
                assertEquals(rows.size, y)
                rows.add(row.copyOf())
            },
        )
        return rows
    }

    private fun renderHlg(
        rgb: ShortArray,
        width: Int,
        height: Int,
        neutral: FloatArray,
        strength: Float,
    ): List<ShortArray> {
        val rows = ArrayList<ShortArray>()
        X2dEngine.renderHlgRows16(
            asset, rgb, width, height, neutral, "standard", 5500f, strength,
            RowSink { y, row ->
                assertEquals(rows.size, y)
                rows.add(row.copyOf())
            },
        )
        return rows
    }
}
