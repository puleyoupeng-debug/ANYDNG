package com.anycam.studio.dcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class DcpProfileTest {

    private fun loadX9u(): DcpProfile {
        assumeTrue("DCP asset missing: ${Ref.ASSET.absolutePath}", Ref.ASSET.exists())
        val p = Ref.loadProfileOrNull()
        assertNotNull("failed to parse bundled X9U DCP", p)
        return p!!
    }

    @Test
    fun parses_matrices_and_illuminants() {
        val p = loadX9u()
        assertNotNull("forwardMatrix1 must be present", p.forwardMatrix1)
        assertEquals(9, p.forwardMatrix1!!.size)
        assertTrue(
            "forwardMatrix1 should match the DCP-stored SRATIONAL values",
            Ref.maxAbsDiff(Ref.FM1, p.forwardMatrix1!!) < 1e-4f,
        )
        assertNotNull("colorMatrix1 must be present", p.colorMatrix1)
        assertTrue(
            "colorMatrix1 should match the DCP-stored SRATIONAL values",
            Ref.maxAbsDiff(Ref.CM1, p.colorMatrix1!!) < 1e-4f,
        )
        assertEquals(17, p.calibrationIlluminant1)
        assertEquals(21, p.calibrationIlluminant2)
        assertEquals(2856.0, p.t1, 1e-6)
        assertEquals(6504.0, p.t2, 1e-6)
    }

    @Test
    fun parses_hue_sat_map() {
        val p = loadX9u()
        val hsm = p.hsm
        assertNotNull("X9U Adobe Standard carries a HueSatMap", hsm)
        assertEquals(90, hsm!!.hd)
        assertEquals(30, hsm.sd)
        assertEquals(false, hsm.srgbEncoded)

        // cell [0,0] -> lookup(h=0, s=0) with zero fractional offsets
        val c00 = hsm.lookup(0f, 0f)
        assertEquals(2.0f, c00[0], 1e-4f)
        assertEquals(1.0f, c00[1], 1e-4f)
        assertEquals(1.0f, c00[2], 1e-4f)

        // cell [45,15]: h = 45*6/90 = 3.0 ; s = 15/29
        val c4515 = hsm.lookup(3.0f, 15f / 29f)
        assertEquals(0.0f, c4515[0], 1e-3f)
        assertEquals(1.5466969f, c4515[1], 1e-3f)
        assertEquals(1.1915710f, c4515[2], 1e-3f)
    }

    @Test
    fun parses_camera_name() {
        val p = loadX9u()
        assertNotNull("model should be set from UniqueCameraModel", p.model)
        assertTrue("model=${p.model}", p.model!!.contains("Find X9") || p.model!!.contains("X9"))
        assertEquals("OPPO", p.make)
    }

    @Test
    fun white_neutral_roundtrip_at_D65() {
        val p = loadX9u()
        val d65 = doubleArrayOf(0.95047, 1.0, 1.08883)
        val (n, cct) = p.neutralOfWhite(d65)
        // D65 sits just off the Planckian locus -> CCT ~ 6505.7 K (from the Python reference).
        assertTrue("cct=$cct", cct in 6500.0..6510.0)
        // G-normalised camera neutral at D65 (reference: [0.4066, 1.0, 0.6443]).
        assertEquals(1.0, n[1], 1e-9)
        assertEquals(0.40660339, n[0], 1e-4)
        assertEquals(0.64429210, n[2], 1e-4)

        val (xyz, _) = p.whiteOfNeutral(n)
        assertTrue(
            "whiteOfNeutral should recover D65",
            Ref.maxAbsDiff(d65, xyz) < 1e-3,
        )
    }

    @Test
    fun fromDngTags_requires_colorMatrix1() {
        val src = DcpProfile.fromDngTags(
            "OPPO", "Find X9", null, null, null, null, 17, 21,
        )
        assertNull("no ColorMatrix1 -> null", src)
    }

    @Test
    fun fromDngTags_builds_usable_profile() {
        val src = DcpProfile.fromDngTags(
            "OPPO", "Find X9", Ref.CM1.copyOf(), null, Ref.FM1.copyOf(), null, 17, 21,
        )
        assertNotNull(src)
        // Same matrices on both ends -> the bridge matrix is the identity.
        val m = DualDcpBridge.buildMatrix(src!!, src, Ref.D65, 1.0f)
        val identity = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        assertTrue(
            "src==dst buildMatrix should be identity (max diff ${Ref.maxAbsDiff(identity, m)})",
            Ref.maxAbsDiff(identity, m) < 1e-3f,
        )
    }

    @Test
    fun invalid_bytes_throw() {
        assertThrows(IllegalArgumentException::class.java) {
            DcpProfile.readDcp(byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7))
        }
        assertThrows(IllegalArgumentException::class.java) {
            // Valid TIFF magic/byte-order but no ColorMatrix1.
            DcpProfile.readDcp(ByteArray(64))
        }
    }
}
