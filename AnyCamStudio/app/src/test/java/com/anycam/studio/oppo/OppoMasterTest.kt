package com.anycam.studio.oppo

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File

class OppoMasterTest {

    @Test
    fun realAssetHasExpectedTablesAndFiniteValues() {
        assertEquals(65536, master.builtin.size)
        assertEquals(1024, master.tonecurve.size)
        assertEquals(12, master.ccmRegions.size)
        assertTrue(master.cap.isFinite() && master.cap > 0f)
        assertTrue(master.luxThreshold.isFinite())
        assertFinite(master.builtin)
        assertFinite(master.tonecurve)
        assertFinite(master.trigX)
        assertFinite(master.trigY)
        assertEquals(6, master.x9uSlots.size)
        assertEquals(6, master.x8uSlots.size)
        assertEquals(6, master.x7uSlots.size)
        master.x9uSlots.forEach {
            assertEquals(OPPO_LMT_VALUES, it.size)
            assertFinite(it)
        }
        master.x8uSlots.forEach { assertEquals(OPPO_LMT_VALUES, it.size) }
        master.x7uSlots.forEach { assertEquals(OPPO_LMT_VALUES, it.size) }
        assertEquals(9, master.sc.size)
        assertEquals(9, master.cwcm.size)
        master.sc.forEach {
            assertEquals(OPPO_GRID_VALUES, it.size)
            assertFinite(it)
        }
        master.cwcm.forEach {
            assertEquals(OPPO_GRID_VALUES, it.size)
            assertFinite(it)
        }
        assertFinite(master.x8uSlots[0])
        assertFinite(master.x8uSlots[1])
        assertFinite(master.x8uSlots[2])
        assertFinite(master.x8uSlots[3])
        assertFinite(master.x8uSlots[4])
        assertFinite(master.x8uSlots[5])
        assertFinite(master.x7uSlots[0])
    }

    @Test
    fun allThreeModelsExposeSixSlotsWithRequiredX8uAndX7uMapping() {
        assertSame(master.x9uSlots, master.slotsFor("x9u"))
        assertSame(master.x8uSlots, master.slotsFor("x8u"))
        assertSame(master.x7uSlots, master.slotsFor("x7u"))
        val plane = OPPO_LMT_SIZE * OPPO_LMT_SIZE * OPPO_LMT_SIZE
        val indices = intArrayOf(0, 1, 12345, plane - 1, plane, plane + 9876, OPPO_LMT_VALUES - 1)
        for (i in indices) {
            assertEquals(
                (1f - X8U_MIDDLE) * master.x8uSlots[0][i] + X8U_MIDDLE * master.x8uSlots[2][i],
                master.x8uSlots[1][i],
                2e-6f,
            )
            assertEquals(
                (1f - X8U_MIDDLE) * master.x8uSlots[3][i] + X8U_MIDDLE * master.x8uSlots[5][i],
                master.x8uSlots[4][i],
                2e-6f,
            )
        }
        for (slot in 1 until 6) assertSame(master.x7uSlots[0], master.x7uSlots[slot])
    }

    @Test
    fun ccmInterpolationHonorsBoundariesGapsAndOuterClamp() {
        val lowLuxLowCct = region(1f, 1f).matrix
        val lowLuxMidCct = region(1f, 2650f).matrix
        val midLuxLowCct = region(280f, 1f).matrix
        val midLuxMidCct = region(280f, 2650f).matrix

        assertMatrixEquals(lowLuxLowCct, master.interpolateCcm(200f, 2500f))
        assertMatrixEquals(lowLuxLowCct, master.interpolateCcm(200f, 2000f))
        assertMatrixEquals(midLuxLowCct, master.interpolateCcm(280f, 2500f))
        assertMatrixEquals(mix(lowLuxLowCct, lowLuxMidCct, 0.5f), master.interpolateCcm(200f, 2575f))
        assertMatrixEquals(mix(lowLuxLowCct, midLuxLowCct, 0.5f), master.interpolateCcm(270f, 2500f))
        assertMatrixEquals(
            mix(mix(lowLuxLowCct, lowLuxMidCct, 0.5f), mix(midLuxLowCct, midLuxMidCct, 0.5f), 0.5f),
            master.interpolateCcm(270f, 2575f),
        )
        assertMatrixEquals(lowLuxLowCct, master.interpolateCcm(-1f, -1000f))
        assertMatrixEquals(region(390f, 4600f).matrix, master.interpolateCcm(2000f, 12000f))
    }

    @Test
    fun trilinearLookupUsesBlueGreenRedLayoutAndAlignCorners() {
        val size = 2
        val plane = size * size * size
        val lut = FloatArray(3 * plane)
        for (c in 0 until 3) {
            for (b in 0 until size) {
                for (g in 0 until size) {
                    for (r in 0 until size) {
                        lut[c * plane + (b * size + g) * size + r] =
                            (c * 100 + r + 10 * g + 100 * b).toFloat()
                    }
                }
            }
        }
        val out = FloatArray(3)
        sampleTrilinear(lut, size, 0.25f, 0.5f, 0.75f, out)
        for (c in 0 until 3) assertEquals(c * 100f + 0.25f + 5f + 75f, out[c], 1e-5f)
        sampleTrilinear(lut, size, 1f, 1f, 1f, out)
        for (c in 0 until 3) assertEquals(c * 100f + 111f, out[c], 0f)
        sampleTrilinear(lut, size, -1f, 2f, 0f, out)
        for (c in 0 until 3) assertEquals(c * 100f + 10f, out[c], 0f)
    }

    @Test
    fun triggerWeightsInterpolateAcrossBothAxesAndPlateaus() {
        val weights = triggerLmtWeights(37.2f, 12.45f, master.trigX, master.trigY)
        assertArrayEquals(floatArrayOf(0.3125f, 0.1875f, 0f, 0.3125f, 0.1875f, 0f), weights, 2e-6f)
        assertEquals(1f, weights.sum(), 1e-6f)

        val plateau = triggerLmtWeights(37.2f, 30f, master.trigX, master.trigY)
        assertArrayEquals(floatArrayOf(0f, 0.5f, 0f, 0f, 0.5f, 0f), plateau, 2e-6f)
        val high = triggerLmtWeights(37.2f, 100f, master.trigX, master.trigY)
        assertArrayEquals(floatArrayOf(0f, 0f, 0.5f, 0f, 0f, 0.5f), high, 2e-6f)
        val low = triggerLmtWeights(37.2f, 0f, master.trigX, master.trigY)
        assertArrayEquals(floatArrayOf(0.5f, 0f, 0f, 0.5f, 0f, 0f), low, 2e-6f)
    }

    @Test
    fun gainMapSdrConversionRetainsAboveRangeLight() {
        val out = FloatArray(3)
        p3ToSrgbLinear(1f, 0f, 0f, out)
        assertEquals(1.2247453f, out[0], 1e-6f)
        assertEquals(0f, out[1], 0f)
        assertEquals(0f, out[2], 0f)
    }

    @Test
    fun strictHeaderRejectsWrongKindBeforeReadingPayload() {
        val bytes = assetFile().readBytes()
        bytes[12] = 98
        val error = runCatching { OppoMasterDecoder.decode(bytes) }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertTrue(error!!.message!!.contains("kind=98"))
    }

    private fun region(luxLo: Float, cctLo: Float): OppoCcmRegion = master.ccmRegions.first {
        it.luxLo == luxLo && it.cctLo == cctLo
    }

    private fun mix(a: FloatArray, b: FloatArray, fraction: Float): FloatArray = FloatArray(9) {
        a[it] * (1f - fraction) + b[it] * fraction
    }

    private fun assertMatrixEquals(expected: FloatArray, actual: FloatArray) {
        assertArrayEquals(expected, actual, 2e-6f)
    }

    private fun assertFinite(values: FloatArray) {
        for (value in values) assertTrue("Non-finite asset value", value.isFinite())
    }

    companion object {
        private lateinit var master: OppoMaster

        @JvmStatic
        @BeforeClass
        fun decodeRealAsset() {
            master = OppoMasterDecoder.decode(assetFile().readBytes())
        }

        private fun assetFile(): File {
            val relative = "src/main/assets/oppo/oppo_master.bin"
            val candidates = listOf(File(relative), File("app/$relative"))
            return candidates.firstOrNull { it.isFile }
                ?: throw AssertionError("Cannot locate real OPPO asset from ${File("").absolutePath}")
        }
    }
}
