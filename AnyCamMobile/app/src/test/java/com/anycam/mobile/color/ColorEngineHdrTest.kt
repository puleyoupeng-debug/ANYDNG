package com.anycam.mobile.color

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-function checks for [ColorEngine.ultraHdrGain], the shared Ultra HDR
 * gain-map value. These mirror OppoEngine's definition (log5 of the HDR/SDR
 * linear-light ratio, clamped to [0, 1]) so the shared encoder's
 * gainMapMax=log2(5) is interpreted identically on every render path.
 */
class ColorEngineHdrTest {

    @Test
    fun ultraHdrGain_isZeroWhenHdrEqualsSdr() {
        assertEquals(0f, ColorEngine.ultraHdrGain(0.5f, 0.5f), 1e-6f)
        assertEquals(0f, ColorEngine.ultraHdrGain(1f, 1f), 1e-6f)
        assertEquals(0f, ColorEngine.ultraHdrGain(0.01f, 0.01f), 1e-6f)
    }

    @Test
    fun ultraHdrGain_isOneAtRatioFive() {
        assertEquals(1f, ColorEngine.ultraHdrGain(5f, 1f), 1e-6f)
        assertEquals(1f, ColorEngine.ultraHdrGain(0.5f, 0.1f), 1e-6f)
    }

    @Test
    fun ultraHdrGain_clampsAboveOneAndBelowZero() {
        // Ratio above 5 -> gain capped at 1.
        assertEquals(1f, ColorEngine.ultraHdrGain(100f, 1f), 0f)
        assertEquals(1f, ColorEngine.ultraHdrGain(50f, 0.1f), 0f)
        // HDR dimmer than SDR -> negative gain clamped to 0.
        assertEquals(0f, ColorEngine.ultraHdrGain(0.2f, 1f), 0f)
    }

    @Test
    fun ultraHdrGain_handlesZeroSdrWithoutDivideByZero() {
        assertEquals(1f, ColorEngine.ultraHdrGain(1f, 0f), 0f)
        assertEquals(0f, ColorEngine.ultraHdrGain(0f, 0f), 0f)
    }

    @Test
    fun ultraHdrGain_isMonotonicInRatio() {
        var prev = -1f
        for (ratio in listOf(0.5f, 1f, 1.5f, 2f, 3f, 4f, 5f, 8f)) {
            val g = ColorEngine.ultraHdrGain(ratio, 1f)
            assertTrue("monotonic break at ratio=$ratio", g >= prev - 1e-6f)
            prev = g
        }
    }

    @Test
    fun ultraHdrGain_matchesLog5Definition() {
        val ln5 = Math.log(5.0)
        for (ratio in listOf(1.2f, 1.7f, 2.5f, 3.3f, 4.8f)) {
            val expected = (Math.log(ratio.toDouble()) / ln5).toFloat().coerceIn(0f, 1f)
            assertEquals("ratio=$ratio", expected, ColorEngine.ultraHdrGain(ratio, 1f), 1e-5f)
        }
    }
}
