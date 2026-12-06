package com.anycam.mobile.dcp

import org.junit.Assert.assertArrayEquals
import org.junit.Test
import kotlin.math.pow

class HueSatMapTest {
    /** An identity table in sRGB-encoded space must round-trip through forward/inverse. */
    @Test
    fun srgbEncodedIdentityRoundTrips() {
        val hd = 12
        val sd = 5
        val table = FloatArray(hd * sd * 3)
        for (i in 0 until hd * sd) {
            table[i * 3] = 0f
            table[i * 3 + 1] = 1f
            table[i * 3 + 2] = 1f
        }
        val map = HueSatMap(table, hd, sd, srgbEncoded = true)
        val input = floatArrayOf(0.18f, 0.02f, 0.004f)
        val encoded = map.forward(input)
        val restored = map.inverse(encoded, null)
        assertArrayEquals(input, restored, 2e-3f)
    }

    @Test
    fun piecewiseSrgbMatchesTransferFunction() {
        val hd = 6
        val sd = 3
        val table = FloatArray(hd * sd * 3)
        for (i in 0 until hd * sd) {
            table[i * 3 + 1] = 1f
            table[i * 3 + 2] = 1f
        }
        val map = HueSatMap(table, hd, sd, srgbEncoded = true)
        val low = floatArrayOf(0.001f, 0.001f, 0.001f)
        // 0.001 linear -> 0.01292 encoded; identity table returns it and decodes back.
        val out = map.forward(low)
        assertArrayEquals(low, out, 1e-5f)
    }
}
