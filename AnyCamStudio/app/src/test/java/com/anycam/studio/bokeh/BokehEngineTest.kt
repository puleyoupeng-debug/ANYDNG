package com.anycam.studio.bokeh

import kotlin.math.abs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BokehEngineTest {
    @Test
    fun cocHasOpticalSignApertureAndFocalScaling() {
        val behind = BokehEngine.cocRadiusPx(2f, 1f, 50f, 1.4f, 3600)
        val expected = (50.0 / (2.0 * 1.4)) * 50.0 / (1000.0 - 50.0) *
            (2000.0 - 1000.0) / 2000.0 * 3600.0 / 36.0
        assertEquals(expected.toFloat(), behind, 1e-3f)
        assertTrue(BokehEngine.cocRadiusPx(0.5f, 1f, 50f, 1.4f, 3600) < 0f)
        assertEquals(0f, BokehEngine.cocRadiusPx(1f, 1f, 50f, 1.4f, 3600), 0f)
        assertEquals(behind * 0.5f,
            BokehEngine.cocRadiusPx(2f, 1f, 50f, 2.8f, 3600), 1e-3f)

        val k = 50.0 / 25.0
        val scaledExpected = (50.0 / (2.0 * 1.4)) * 50.0 / (1000.0 * k - 50.0) *
            (2000.0 * k - 1000.0 * k) / (2000.0 * k) * 3600.0 / 36.0
        assertEquals(scaledExpected.toFloat(),
            BokehEngine.cocRadiusPx(2f, 1f, 50f, 1.4f, 3600, 25f), 1e-3f)
        assertThrows(IllegalArgumentException::class.java) {
            BokehEngine.cocRadiusPx(1f, 1f, 50f, 0.6f, 100)
        }
    }

    @Test
    fun focusedPlaneAndMissingDepthAreExactNoOps() {
        val input = ShortArray(31 * 17 * 3) { ((it * 37 + it / 7 * 13) and 0xFFFF).toShort() }
        val plane = DepthMap.plane(31, 17, 1.25f)
        val focused = BokehEngine.apply(input, 31, 17, plane,
            BokehOptions(look = BokehLook.ONION, focusM = 1.25f, workLong = 24))
        assertArrayEquals(input, focused)
        assertNotSame(input, focused)
        assertArrayEquals(input, BokehEngine.apply(input, 31, 17, null, BokehOptions()))
        assertArrayEquals(input, BokehEngine.apply(input, 31, 17, null,
            BokehOptions(focusM = 2f)))
    }

    @Test
    fun allLooksPreserveGrayEnergyAndBrightBorders() {
        val width = 192
        val height = 128
        val gray = ShortArray(width * height * 3) { 24000 }
        val depthValues = FloatArray(width * height) { i ->
            if (i % width < width / 2) 0.45f else 4f
        }
        val depth = DepthMap(width, height, depthValues)
        for (look in BokehLook.values()) {
            val result = BokehEngine.apply(gray, width, height, depth,
                BokehOptions(look = look, focalMm = 135f, fNumber = 0.7f,
                    focusM = 1.1f, workLong = 192))
            var sum = 0L
            for (value in result) {
                val v = value.toInt() and 0xFFFF
                assertTrue("$look changed gray to $v", abs(v - 24000) <= 2)
                sum += v
            }
            assertEquals(24000.0 * result.size, sum.toDouble(), 2.0 * result.size)
        }
    }

    @Test
    fun backgroundBlursWhileCentralFocusStaysSharp() {
        val width = 96
        val height = 64
        val image = ShortArray(width * height * 3)
        val lamp = (32 * width + 12) * 3
        image[lamp] = 60000.toShort()
        image[lamp + 1] = 50000.toShort()
        image[lamp + 2] = 40000.toShort()
        val centre = (32 * width + 48) * 3
        image[centre] = 50000.toShort()
        image[centre + 1] = 10000.toShort()
        image[centre + 2] = 30000.toShort()
        val depth = DepthMap(width, height, FloatArray(width * height) { i ->
            val x = i % width
            val y = i / width
            if (x in 36..59 && y in 24..39) 1f else 4f
        })
        val options = BokehOptions(focalMm = 85f, fNumber = 1f, focusM = 1f, workLong = 96)
        val result = BokehEngine.apply(image, width, height, depth, options)
        val originalPeak = image[lamp].toInt() and 0xFFFF
        val blurredPeak = result[lamp].toInt() and 0xFFFF
        assertTrue("Background point did not spread: $blurredPeak", blurredPeak < originalPeak / 2)
        val neighbour = (32 * width + 16) * 3
        assertTrue((result[neighbour].toInt() and 0xFFFF) > 0)
        for (c in 0 until 3) {
            assertEquals((image[centre + c].toInt() and 0xFFFF).toDouble(),
                (result[centre + c].toInt() and 0xFFFF).toDouble(), 1.0)
        }
    }

    @Test
    fun automaticFocusUsesCentralDepth() {
        val width = 48
        val height = 32
        val image = ShortArray(width * height * 3) { (1000 + (it * 31 % 50000)).toShort() }
        val depth = DepthMap(width, height, FloatArray(width * height) { i ->
            val x = i % width
            val y = i / width
            if (x in 16..31 && y in 8..23) 1f else 5f
        })
        val result = BokehEngine.apply(image, width, height, depth,
            BokehOptions(focalMm = 50f, fNumber = 1.4f, focusM = null, workLong = 48))
        val centre = (16 * width + 24) * 3
        for (c in 0 until 3) {
            assertEquals((image[centre + c].toInt() and 0xFFFF).toDouble(),
                (result[centre + c].toInt() and 0xFFFF).toDouble(), 1.0)
        }
    }

    @Test
    fun apertureEndpointsAndTinyWorkResolutionAreSafe() {
        val width = 19
        val height = 11
        val gray = ShortArray(width * height * 3) { 10000 }
        val depth = DepthMap(width, height, FloatArray(width * height) { if (it % 3 == 0) 0.4f else 3f })
        for (aperture in floatArrayOf(0.7f, 22f)) {
            val result = BokehEngine.apply(gray, width, height, depth,
                BokehOptions(look = BokehLook.BLADES, focalMm = 35f, fNumber = aperture,
                    focusM = 1f, workLong = 7))
            for (value in result) assertEquals(10000.0, (value.toInt() and 0xFFFF).toDouble(), 2.0)
        }
    }

    @Test
    fun layerCentresScaleWithWorkResolution() {
        val fine = BokehEngine.signedCentres(floatArrayOf(40f), 3072)
        val coarse = BokehEngine.signedCentres(floatArrayOf(10f), 768)
        assertEquals(fine.size, coarse.size)
        for (i in fine.indices) assertEquals(fine[i] * 0.25f, coarse[i], 1e-6f)
    }

    @Test
    fun rejectsInvalidImageLensAndDepthInputs() {
        assertThrows(IllegalArgumentException::class.java) {
            BokehEngine.apply(ShortArray(2), 1, 1, null, BokehOptions())
        }
        assertThrows(IllegalArgumentException::class.java) {
            BokehEngine.apply(ShortArray(3), 1, 1, null, BokehOptions(focalMm = 0f))
        }
        assertThrows(IllegalArgumentException::class.java) {
            BokehEngine.apply(ShortArray(3), 1, 1, null, BokehOptions(fNumber = 23f))
        }
        assertThrows(IllegalArgumentException::class.java) {
            BokehEngine.apply(ShortArray(3), 1, 1, null, BokehOptions(photoFocalMm = Float.NaN))
        }
        assertThrows(IllegalArgumentException::class.java) {
            BokehEngine.apply(ShortArray(3), 1, 1, null, BokehOptions(workLong = 0))
        }
    }

    @Test
    fun exposesExactlySevenLabelledBasicLooks() {
        assertArrayEquals(arrayOf(BokehLook.CLEAN, BokehLook.CREAMY, BokehLook.SOAP,
            BokehLook.NISEN, BokehLook.CATEYE, BokehLook.ONION, BokehLook.BLADES),
            BokehLook.values())
        for (look in BokehLook.values()) assertTrue(look.label.isNotBlank())
    }
}
