package com.anycam.mobile.dcp

import org.junit.Assert.assertEquals
import org.junit.Test

class HueSatMapTest {
    @Test
    fun identitySrgbMapRoundTripsLinearInput() {
        val table = FloatArray(6 * 4 * 3) { i -> if (i % 3 == 0) 0f else 1f }
        val hsm = HueSatMap(table, hd = 6, sd = 4, srgbEncoded = true)
        val input = floatArrayOf(0.18f, 0.42f, 0.75f)
        val output = hsm.inverse(hsm.forward(input), null)
        for (i in 0 until 3) assertEquals(input[i].toDouble(), output[i].toDouble(), 2e-4)
    }

    @Test
    fun inverseUsesSrgbEncodedInputDomain() {
        val table = FloatArray(6 * 4 * 3) { i -> if (i % 3 == 0) 0f else 1f }
        val hsm = HueSatMap(table, hd = 6, sd = 4, srgbEncoded = true)
        val input = floatArrayOf(0.0031308f, 0.04045f, 1.2f)
        val output = hsm.inverse(input, null)
        for (i in 0 until 3) assertEquals(input[i].toDouble(), output[i].toDouble(), 2e-4)
    }
}
