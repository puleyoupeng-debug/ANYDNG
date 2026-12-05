package com.anycam.mobile.oppo

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Pure-JVM unit tests for [OppoMaster] / [OppoMasterDecoder].
 *
 * No Android dependencies: the model + decoder are host-JVM friendly, so these
 * can exercise the real `oppo_master.bin` asset on the developer machine. If the
 * asset is missing (e.g. running from a different working directory) the tests
 * are skipped via `assumeTrue` rather than failing.
 *
 * All reference values were extracted from the upstream Python
 * `anycam/engines/oppo.py` running on the same bin
 * (SHA256 5da0ab074de1676b55cb76da02f37a91adfc7a8c87b40267e33493026956faa4).
 */
class OppoMasterTest {

    private fun loadMaster(): OppoMaster {
        val f = File("src/main/assets/oppo/oppo_master.bin")
        assumeTrue("oppo_master.bin missing (cwd=${File(".").absolutePath}); skipping", f.exists())
        return OppoMasterDecoder.decode(f.readBytes())
    }

    // --------------------------------------------------------------- header scalars
    @Test
    fun decodes_header_scalars() {
        val m = loadMaster()
        assertEquals("cap", 0.7760684f, m.cap, 1e-5f)
        assertEquals("luxThr", 280f, m.luxThr, 1e-3f)
        assertEquals("greyLin", 0.02353535f, m.greyLin, 1e-7f)
        assertEquals("greyCode", 0.39100685715675354, m.greyCode.toDouble(), 1e-7)
        assertArrayEquals("trigX", floatArrayOf(195f, 550f), m.trigX, 1e-3f)
        assertArrayEquals("trigY", floatArrayOf(50f, 250f, 500f, 700f), m.trigY, 1e-3f)
    }

    @Test
    fun decodes_array_shapes() {
        val m = loadMaster()
        assertEquals(12, m.ccmRegions.size)
        assertEquals(OppoMaster.BUILTIN_SIZE, m.builtin.size)
        assertEquals(OppoMaster.TONECURVE_SIZE, m.tonecurve.size)
        assertEquals(OppoMaster.N_LMT, m.lmt.size)
        assertEquals(OppoMaster.N_SC, m.sc.size)
        assertEquals(OppoMaster.N_SC, m.cwcm.size)
        assertEquals(OppoMaster.N_X8, m.x8u.size)
        assertEquals(OppoMaster.N_X7, m.x7u.size)
    }

    // --------------------------------------------------------------- TriggerBIN
    private fun assertWeights(m: OppoMaster, avgLuma: Float, ratio: Float, expected: FloatArray) {
        val w = m.triggerLmtWeights(avgLuma, ratio)
        var sum = 0f
        for (v in w) sum += v
        assertEquals("weights must sum to 1 (avgLuma=$avgLuma ratio=$ratio)", 1f, sum, 1e-5f)
        for (i in 0 until 6) {
            assertEquals(
                "weight[$i] for (avgLuma=$avgLuma, ratio=$ratio)",
                expected[i], w[i], 1e-4f,
            )
        }
    }

    @Test
    fun trigger_lmt_weights_match_golden() {
        val m = loadMaster()
        assertWeights(m, 0.0f, 0.0f, floatArrayOf(1f, 0f, 0f, 0f, 0f, 0f))
        assertWeights(m, 0.3f, 5.0f, floatArrayOf(0.9975f, 0.0025f, 0f, 0f, 0f, 0f))
        assertWeights(m, 0.4f, 6.0f, floatArrayOf(0.9475f, 0.0525f, 0f, 0f, 0f, 0f))
        assertWeights(m, 0.5f, 8.0f, floatArrayOf(0.8475f, 0.1525f, 0f, 0f, 0f, 0f))
    }

    @Test
    fun trigger_lmt_plateaus() {
        val m = loadMaster()
        // Very high ratio -> wy = 2 -> c0 = 1, fc = 1 -> full weight on slot 2.
        assertWeights(m, 0.1f, 100f, floatArrayOf(0f, 0f, 1f, 0f, 0f, 0f))
        // Very low ratio -> wy = 0 -> full weight on slot 0.
        assertWeights(m, 0.1f, 0.0001f, floatArrayOf(1f, 0f, 0f, 0f, 0f, 0f))
    }

    @Test
    fun trigger_lmt_high_avg_luma_selects_upper_branch() {
        val m = loadMaster()
        // avgLuma large -> wx = 1 -> weights move to slots 3/4/5.
        // ratio at plateau high (wy=2, fc=1) + wx=1 -> slot 5.
        val w = m.triggerLmtWeights(1000f, 100f)
        assertWeights(m, 1000f, 100f, floatArrayOf(0f, 0f, 0f, 0f, 0f, 1f))
        // Sanity: a mid scene blends, no NaN / negative.
        val w2 = m.triggerLmtWeights(0.35f, 5.5f)
        for (v in w2) assertTrue("weight $v in [0,1]", v in 0f..1f)
    }

    // --------------------------------------------------------------- CCM interpolation
    @Test
    fun ccm_interpolation_matches_golden() {
        val m = loadMaster()
        assertArrayEquals(
            "(lux=0, cct=2000)",
            floatArrayOf(
                1.0834f, -0.134809f, 0.051409f,
                -0.071839f, 1.016813f, 0.042026f,
                0.042246f, -0.685332f, 1.643086f,
            ),
            m.interpolateCcm(0f, 2000f), 1e-4f,
        )
        assertArrayEquals(
            "(lux=200, cct=4500)",
            floatArrayOf(
                1.052478f, -0.087264f, 0.029846f,
                -0.074357f, 1.173022f, -0.103018f,
                0.052072f, -0.500456f, 1.445703f,
            ),
            m.interpolateCcm(200f, 4500f), 1e-4f,
        )
        assertArrayEquals(
            "(lux=100000, cct=10000) — clamped to last lux/cct region",
            floatArrayOf(
                1.066055f, -0.042592f, -0.023463f,
                -0.076341f, 1.263829f, -0.200487f,
                0.036547f, -0.457883f, 1.421337f,
            ),
            m.interpolateCcm(100000f, 10000f), 1e-4f,
        )
    }

    @Test
    fun ccm_region_bins_and_clamps() {
        val m = loadMaster()
        // 12 regions = 3 lux bins x 4 cct bins
        assertEquals(3, m.luxBins.size)
        assertEquals(4, m.cctBins.size)
        assertEquals(1f to 260f, m.luxBins[0])
        assertEquals(280f to 370f, m.luxBins[1])
        assertEquals(390f to 999f, m.luxBins[2])

        // Out-of-range lux/cct must NOT extrapolate: clamp to the boundary region.
        val firstLux = m.interpolateCcm(0f, 2000f)
        assertArrayEquals("lux below first bin clamps to bin 0", firstLux, m.interpolateCcm(260f, 2000f), 1e-5f)
        val lastLux = m.interpolateCcm(100000f, 10000f)
        assertArrayEquals("lux above last bin clamps to bin 2", lastLux, m.interpolateCcm(390f, 10000f), 1e-5f)

        val firstCct = m.interpolateCcm(200f, 1f)
        assertArrayEquals("cct below first bin clamps to bin 0", firstCct, m.interpolateCcm(200f, 2500f), 1e-5f)
        val lastCct = m.interpolateCcm(200f, 100000f)
        assertArrayEquals("cct above last bin clamps to bin 3", lastCct, m.interpolateCcm(200f, 4600f), 1e-5f)
    }

    // --------------------------------------------------------------- ProProc builtin gamma
    @Test
    fun builtin_gamma_endpoints_and_grey() {
        val m = loadMaster()
        assertEquals("builtinAt(0)", 0f, m.builtinAt(0f), 1e-6f)
        // builtin(1.0) = 0.77614856 (the table max), which is ≈ cap (0.7760684).
        assertEquals("builtinAt(1) ≈ cap", m.cap, m.builtinAt(1f), 1e-3f)
        assertEquals("builtinAt(1) exact", 0.7761485576629639, m.builtinAt(1f).toDouble(), 1e-5)
        assertEquals("greyCode", 0.39100685715675354, m.greyCode.toDouble(), 1e-7)
        // grey_code should equal builtin lookup at grey_lin.
        assertEquals(
            "greyCode == builtinAt(greyLin)",
            m.greyCode, m.builtinAt(m.greyLin), 1e-4f,
        )
    }

    @Test
    fun builtin_gamma_is_monotonic_non_decreasing() {
        val m = loadMaster()
        // Raw table: every consecutive sample must not decrease (allow float eps).
        for (i in 0 until m.builtin.size - 1) {
            assertTrue(
                "builtin not monotonic at index $i: ${m.builtin[i]} > ${m.builtin[i + 1]}",
                m.builtin[i] <= m.builtin[i + 1] + 1e-6f,
            )
        }
        // Lookup sweep: builtinAt over [0,1] must also be non-decreasing.
        var prev = m.builtinAt(0f)
        var x = 0f
        val steps = 2000
        for (s in 1..steps) {
            x = s.toFloat() / steps
            val v = m.builtinAt(x)
            assertTrue("builtinAt decreased at x=$x: $prev > $v", prev <= v + 1e-6f)
            prev = v
        }
    }

    // --------------------------------------------------------------- LMT slot mapping
    @Test
    fun lmt_slot_x9u_equals_raw_lmt() {
        val m = loadMaster()
        // For x9u, slot s maps directly to lmt[s].
        for (s in 0 until 6) {
            for (ch in 0 until 3) {
                val b = 10; val g = 20; val r = 30
                val expected = m.lmt[OppoMaster.lmtIdx(s, ch, b, g, r)]
                assertEquals(
                    "x9u slot $s ch $ch",
                    expected, m.lmtSlotValue("x9u", s, ch, b, g, r), 0f,
                )
            }
        }
    }

    @Test
    fun lmt_slot_x8u_middle_is_blend() {
        val m = loadMaster()
        // Per lux entry e: slot[3e] = cool, slot[3e+2] = warm,
        // slot[3e+1] = (1 - X8U_MIDDLE) * cool + X8U_MIDDLE * warm.
        for (e in 0 until 2) {
            val coolSlot = 3 * e
            val midSlot = 3 * e + 1
            val warmSlot = 3 * e + 2
            for (ch in 0 until 3) {
                val b = 10; val g = 20; val r = 30
                val cool = m.lmtSlotValue("x8u", coolSlot, ch, b, g, r)
                val warm = m.lmtSlotValue("x8u", warmSlot, ch, b, g, r)
                val mid = m.lmtSlotValue("x8u", midSlot, ch, b, g, r)
                val expected = (1f - OppoMaster.X8U_MIDDLE) * cool + OppoMaster.X8U_MIDDLE * warm
                assertEquals(
                    "x8u e=$e ch=$ch mid blend",
                    expected, mid, 1e-6f,
                )
            }
        }
        // Sanity: cool/warm slots read the raw x8u array at the expected indices.
        val rawCool = m.x8u[OppoMaster.x8Idx(0, 1, 10, 20, 30)]
        assertEquals("x8u slot 0 == x8u[0]", rawCool, m.lmtSlotValue("x8u", 0, 1, 10, 20, 30), 0f)
        val rawWarm = m.x8u[OppoMaster.x8Idx(1, 1, 10, 20, 30)]
        assertEquals("x8u slot 2 == x8u[1]", rawWarm, m.lmtSlotValue("x8u", 2, 1, 10, 20, 30), 0f)
    }

    @Test
    fun lmt_slot_x7u_all_slots_identical() {
        val m = loadMaster()
        // x7u: every slot is the single Find X7 Ultra master LMT.
        for (s in 1 until 6) {
            for (ch in 0 until 3) {
                val b = 5; val g = 15; val r = 25
                val base = m.lmtSlotValue("x7u", 0, ch, b, g, r)
                assertEquals(
                    "x7u slot $s should equal slot 0 (ch=$ch)",
                    base, m.lmtSlotValue("x7u", s, ch, b, g, r), 0f,
                )
            }
        }
        // And it reads the raw x7u array.
        val raw = m.x7u[OppoMaster.x7Idx(1, 5, 15, 25)]
        assertEquals("x7u slot 0 == x7u raw", raw, m.lmtSlotValue("x7u", 0, 1, 5, 15, 25), 0f)
    }

    @Test
    fun lmt_slot_count_is_six_for_all_looks() {
        val m = loadMaster()
        assertEquals(6, m.lmtSlotCount)
    }

    @Test
    fun unknown_look_throws() {
        val m = loadMaster()
        var threw = false
        try {
            m.lmtSlotValue("x100u", 0, 0, 0, 0, 0)
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("unknown look must throw IllegalArgumentException", threw)
    }
}
