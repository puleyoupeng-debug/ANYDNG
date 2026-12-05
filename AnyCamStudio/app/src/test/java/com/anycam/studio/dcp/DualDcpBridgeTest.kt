package com.anycam.studio.dcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class DualDcpBridgeTest {

    private fun loadX9u(): DcpProfile {
        assumeTrue("DCP asset missing: ${Ref.ASSET.absolutePath}", Ref.ASSET.exists())
        val p = Ref.loadProfileOrNull()
        assertNotNull(p)
        return p!!
    }

    private val identity = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

    @Test
    fun scene_matrices_match_python_reference() {
        val p = loadX9u()
        val d65 = doubleArrayOf(0.95047, 1.0, 1.08883)
        val (mToPp, _, srgb) = p.toSceneParams(d65)
        assertTrue(
            "toSceneParams(D65) vs Python reference (max diff ${Ref.maxAbsDiff(Ref.M_TO_PP, mToPp)})",
            Ref.maxAbsDiff(Ref.M_TO_PP, mToPp) < 1e-3,
        )
        assertEquals(false, srgb)
        val (mFromPp, _, _) = p.fromSceneParams(d65)
        assertTrue(
            "fromSceneParams(D65) vs Python reference (max diff ${Ref.maxAbsDiff(Ref.M_FROM_PP, mFromPp)})",
            Ref.maxAbsDiff(Ref.M_FROM_PP, mFromPp) < 1e-3,
        )
    }

    @Test
    fun buildMatrix_is_identity_when_src_equals_dst() {
        val p = loadX9u()
        val m = DualDcpBridge.buildMatrix(p, p, Ref.D65, 1.0f)
        assertTrue(
            "src==dst buildMatrix should be identity (max diff ${Ref.maxAbsDiff(identity, m)})",
            Ref.maxAbsDiff(identity, m) < 1e-3f,
        )
    }

    @Test
    fun buildMatrix_scales_by_k() {
        val p = loadX9u()
        val m = DualDcpBridge.buildMatrix(p, p, Ref.D65, 2.5f)
        val scaled = identity.copyOf().also { for (i in it.indices) it[i] *= 2.5f }
        assertTrue(
            "k=2.5 should scale the identity (max diff ${Ref.maxAbsDiff(scaled, m)})",
            Ref.maxAbsDiff(scaled, m) < 1e-3f,
        )
    }

    @Test
    fun buildMatrix_distinct_profiles_not_identity() {
        val p = loadX9u()
        // src uses illuminant #1 matrices, dst uses illuminant #2 -> different at D65 (weight=1).
        val src = DcpProfile.fromDngTags(
            "Src", "Src", p.colorMatrix1!!, null, p.forwardMatrix1!!, null, 17, 21,
        )!!
        val dst = DcpProfile.fromDngTags(
            "Dst", "Dst", p.colorMatrix2!!, null, p.forwardMatrix2!!, null, 17, 21,
        )!!
        val m = DualDcpBridge.buildMatrix(src, dst, Ref.D65, 1.0f)
        assertTrue(
            "distinct matrices must not cancel to identity (max diff ${Ref.maxAbsDiff(identity, m)})",
            Ref.maxAbsDiff(identity, m) > 1e-2f,
        )
    }

    @Test
    fun bridge_preserves_neutral_grey_with_and_without_hsm() {
        val p = loadX9u()
        val d65 = doubleArrayOf(0.95047, 1.0, 1.08883)
        val n = p.neutralOfWhite(d65).first
        val pixel = floatArrayOf(
            (n[0] * 0.18).toFloat(),
            (n[1] * 0.18).toFloat(),
            (n[2] * 0.18).toFloat(),
        )
        for (useHsm in booleanArrayOf(false, true)) {
            val fn = DualDcpBridge.create(p, p, Ref.D65, 1.0f, useHsm = useHsm)
            val out = fn(pixel)
            assertTrue(
                "neutral grey must be preserved (useHsm=$useHsm, diff ${Ref.maxAbsDiff(pixel, out)})",
                Ref.maxAbsDiff(pixel, out) < 1e-3f,
            )
        }
    }

    @Test
    fun bridge_roundtrips_colored_pixel_matrix_only() {
        val p = loadX9u()
        val d65 = doubleArrayOf(0.95047, 1.0, 1.08883)
        val n = p.neutralOfWhite(d65).first
        // A non-neutral pixel scaled so it stays in a sane range.
        val pixel = floatArrayOf(
            (n[0] * 0.30f).toFloat(),
            (n[1] * 0.10f).toFloat(),
            (n[2] * 0.06f).toFloat(),
        )
        val fn = DualDcpBridge.create(p, p, Ref.D65, 1.0f, useHsm = false)
        val out = fn(pixel)
        assertTrue(
            "matrix-only roundtrip should be exact (diff ${Ref.maxAbsDiff(pixel, out)})",
            Ref.maxAbsDiff(pixel, out) < 1e-4f,
        )
    }

    @Test
    fun bridge_roundtrips_colored_pixel_with_hsm() {
        val p = loadX9u()
        val d65 = doubleArrayOf(0.95047, 1.0, 1.08883)
        val n = p.neutralOfWhite(d65).first
        val pixel = floatArrayOf(
            (n[0] * 0.30f).toFloat(),
            (n[1] * 0.10f).toFloat(),
            (n[2] * 0.06f).toFloat(),
        )
        val fn = DualDcpBridge.create(p, p, Ref.D65, 1.0f, useHsm = true)
        val out = fn(pixel)
        // HSM inverse is fixed-point; src==dst round-trips to ~1e-5 in the Python reference.
        assertTrue(
            "HSM roundtrip should be close (diff ${Ref.maxAbsDiff(pixel, out)})",
            Ref.maxAbsDiff(pixel, out) < 1e-2f,
        )
    }

    @Test
    fun bridge_neutral_when_source_lacks_hsm() {
        // Real use case: source built from DNG metadata (no HSM), target is the X9U Adobe Standard.
        // A neutral grey must still map to the target neutral (HSM is inert at zero saturation).
        val p = loadX9u()
        val src = DcpProfile.fromDngTags(
            "Src", "Src", p.colorMatrix1!!, p.colorMatrix2, p.forwardMatrix1!!, p.forwardMatrix2,
            p.calibrationIlluminant1, p.calibrationIlluminant2,
        )!!
        val d65 = doubleArrayOf(0.95047, 1.0, 1.08883)
        val n = src.neutralOfWhite(d65).first
        val pixel = floatArrayOf(
            (n[0] * 0.18).toFloat(),
            (n[1] * 0.18).toFloat(),
            (n[2] * 0.18).toFloat(),
        )
        val fn = DualDcpBridge.create(src, p, Ref.D65, 1.0f, useHsm = true)
        val out = fn(pixel)
        // Target neutral at the same white equals src neutral (same matrices) -> output == input.
        assertTrue(
            "neutral preserved when source has no HSM (diff ${Ref.maxAbsDiff(pixel, out)})",
            Ref.maxAbsDiff(pixel, out) < 1e-3f,
        )
    }
}
