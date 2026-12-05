package com.anycam.mobile.bokeh

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BokehEngineTest {

    // ---- CoC: numerical invariants ---------------------------------------

    @Test
    fun cocIsZeroAtFocus() {
        assertEquals(0f, BokehEngine.cocRadiusPx(2f, 2f, 50f, 1.4f, 3072), 0f)
        assertEquals(0f, BokehEngine.cocRadiusPx(5f, 5f, 85f, 2.8f, 4000), 1e-5f)
    }

    @Test
    fun cocForegroundIsNegativeBackgroundPositive() {
        // 50 mm f/1.4, focused at 2 m on a 3072 px sensor
        val fg = BokehEngine.cocRadiusPx(1f, 2f, 50f, 1.4f, 3072)
        val bg = BokehEngine.cocRadiusPx(4f, 2f, 50f, 1.4f, 3072)
        assertTrue("foreground CoC must be negative, got $fg", fg < 0f)
        assertTrue("background CoC must be positive, got $bg", bg > 0f)
        // magnitude cross-check against the thin-lens formula (mm -> px)
        assertEquals(-39.064f, fg, 0.05f)
        assertEquals(19.532f, bg, 0.05f)
    }

    @Test
    fun cocScalesWithLongSidePx() {
        val a = BokehEngine.cocRadiusPx(1f, 2f, 50f, 1.4f, 3072)
        val b = BokehEngine.cocRadiusPx(1f, 2f, 50f, 1.4f, 1536)
        assertEquals(a / 2f, b, 1e-3f)
    }

    @Test
    fun cocPhotoFocalMmAppliesPerspectiveScale() {
        // photoFocalMm = half the lens focal => every distance doubles (k=2)
        val noScale = BokehEngine.cocRadiusPx(1f, 2f, 50f, 1.4f, 3072, photoFocalMm = null)
        val scaled = BokehEngine.cocRadiusPx(1f, 2f, 50f, 1.4f, 3072, photoFocalMm = 25f)
        assertNotEquals("photoFocalMm must change the CoC", noScale, scaled, 1e-3f)
        // with k=2 the object recedes, so |coc| shrinks
        assertEquals(-19.287f, scaled, 0.05f)
        assertTrue(abs(scaled) < abs(noScale))
        // equal focal/photo focal is a no-op
        val same = BokehEngine.cocRadiusPx(1f, 2f, 50f, 1.4f, 3072, photoFocalMm = 50f)
        assertEquals(noScale, same, 1e-4f)
    }

    @Test
    fun cocRejectsBadArguments() {
        assertThrows(IllegalArgumentException::class.java) {
            BokehEngine.cocRadiusPx(1f, 2f, 0f, 1.4f, 3072)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BokehEngine.cocRadiusPx(1f, 2f, 50f, 0f, 3072)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BokehEngine.cocRadiusPx(1f, 2f, 50f, 1.4f, 0)
        }
    }

    // ---- no depth => focus plane => copy ----------------------------------

    @Test
    fun noDepthReturnsInputCopy() {
        val rgb = ShortArray(3 * 2 * 2) { it.toShort() }
        val out = BokehEngine.apply(rgb, 2, 2, depth = null, options = BokehOptions())
        assertNotSame("must return a copy, not the same instance", rgb, out)
        assertArrayEquals(rgb, out)
    }

    // ---- signedCentres scales with workLong -------------------------------

    @Test
    fun signedCentresContainsZeroAndLimitEndpoints() {
        val c3072 = BokehEngine.signedCentres(3072)
        assertEquals(43, c3072.size) // 21 negative + 0 + 21 positive
        assertEquals(-242f, c3072.first(), 0f)
        assertEquals(242f, c3072.last(), 0f)
        assertTrue(c3072.contains(0f))
        for (i in 1 until c3072.size) assertTrue(c3072[i] > c3072[i - 1])
    }

    @Test
    fun signedCentresScalesProportionallyWithWorkLong() {
        val c768 = BokehEngine.signedCentres(768)
        val c1536 = BokehEngine.signedCentres(1536)
        assertEquals(c768.size, c1536.size)
        // workLong 1536 -> scale 0.5; workLong 768 -> scale 0.25: exactly 2x
        for (i in c768.indices) {
            assertEquals(c768[i] * 2f, c1536[i], 1e-4f)
        }
        // limit endpoint scales: 242 * workLong / 3072
        assertEquals(60.5f, c768.last(), 1e-4f)
        assertEquals(121f, c1536.last(), 1e-4f)
    }

    @Test
    fun signedCentresCapsAt3072() {
        val capped = BokehEngine.signedCentres(6144)
        val at3072 = BokehEngine.signedCentres(3072)
        assertEquals(at3072.size, capped.size)
        for (i in at3072.indices) assertEquals(at3072[i], capped[i], 0f)
    }

    // ---- invalid input throws ---------------------------------------------

    @Test
    fun applyRejectsBadDimensions() {
        val rgb = ShortArray(12)
        assertThrows(IllegalArgumentException::class.java) {
            BokehEngine.apply(rgb, 0, 2, DepthMap.plane(2, 2, 1f), BokehOptions())
        }
        assertThrows(IllegalArgumentException::class.java) {
            BokehEngine.apply(ShortArray(11), 2, 2, DepthMap.plane(2, 2, 1f), BokehOptions())
        }
    }

    @Test
    fun applyRejectsBadOptions() {
        val rgb = ShortArray(12)
        val d = DepthMap.plane(2, 2, 1f)
        assertThrows(IllegalArgumentException::class.java) {
            BokehEngine.apply(rgb, 2, 2, d, BokehOptions(fNumber = 0.5f))
        }
        assertThrows(IllegalArgumentException::class.java) {
            BokehEngine.apply(rgb, 2, 2, d, BokehOptions(fNumber = 30f))
        }
        assertThrows(IllegalArgumentException::class.java) {
            BokehEngine.apply(rgb, 2, 2, d, BokehOptions(focalMm = 0f))
        }
        assertThrows(IllegalArgumentException::class.java) {
            BokehEngine.apply(rgb, 2, 2, d, BokehOptions(workLong = 8))
        }
        assertThrows(IllegalArgumentException::class.java) {
            BokehEngine.apply(rgb, 2, 2, d, BokehOptions(photoFocalMm = -1f))
        }
    }

    // ---- render smoke test (exercises the whole pipeline without crashing)

    @Test
    fun applyWithDepthProducesStableOutput() {
        val w = 64; val h = 48
        val rgb = ShortArray(w * h * 3) { i ->
            // a mid-grey scene with a bright highlight
            ((i % 7) * 4000 + 8000).coerceIn(0, 65535).toShort()
        }
        // foreground at 1 m, background at 5 m, focused at 2 m -> strong, signed blur
        val values = FloatArray(w * h) { i -> if (i % 3 == 0) 1f else 5f }
        val depth = DepthMap(w, h, values)
        for (look in BokehLook.entries) {
            val opts = BokehOptions(look = look, focalMm = 50f, fNumber = 1.4f, focusM = 2f, workLong = 128)
            val out = BokehEngine.apply(rgb, w, h, depth, opts)
            assertEquals(w * h * 3, out.size)
            // output stays within the 16-bit unsigned range
            for (v in out) {
                val u = v.toInt() and 0xFFFF
                assertTrue("output sample out of range: $u", u in 0..65535)
            }
            // at least some pixels changed (genuine blur happened)
            assertFalse("look $look should blur the frame", out.contentEquals(rgb))
        }
    }

    @Test
    fun applyWithEverythingInFocusReturnsNearInput() {
        val w = 32; val h = 32
        val rgb = ShortArray(w * h * 3) { ((it and 0xFF) * 256).toShort() }
        // every pixel at the focus distance -> all CoC 0 after the dof clamp
        val depth = DepthMap.plane(w, h, 2f)
        val out = BokehEngine.apply(rgb, w, h, depth, BokehOptions(focusM = 2f))
        assertEquals(rgb.size, out.size)
        // in-focus copy: pixel values should match (detail restoration brings them back)
        var maxDiff = 0
        for (i in rgb.indices) {
            val a = rgb[i].toInt() and 0xFFFF
            val b = out[i].toInt() and 0xFFFF
            maxDiff = maxOf(maxDiff, kotlin.math.abs(a - b))
        }
        assertTrue("in-focus pixels should be preserved, max diff $maxDiff", maxDiff <= 2)
    }

    private fun abs(x: Float): Float = if (x < 0f) -x else x

    private fun <T : Throwable> assertThrows(cls: Class<T>, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            if (cls.isInstance(t)) return
            fail("expected ${cls.name} but got ${t::class.java.name}: ${t.message}")
        }
        fail("expected ${cls.name} to be thrown")
    }
}
