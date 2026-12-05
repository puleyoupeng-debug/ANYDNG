package com.anycam.mobile.color

import com.anycam.mobile.dcp.ColorMath
import com.anycam.mobile.raw.DngMetadata
import kotlin.math.abs

/**
 * Builds color-pipeline matrices from DNG metadata.
 *
 * Two main outputs:
 *
 *   - [buildCalibrationMatrix] — cam_rgb → ProPhoto_D50 (3x3 row-major).
 *     This is the "source calibration" matrix: takes a pixel in the source camera's
 *     linear sensor RGB to ProPhoto_D50 working space. Plugged in at the head of
 *     ColorEngine's pipeline.
 *
 *   - [PROPHOTO_TO_SRGB_LINEAR] — ProPhoto_D50 → linear sRGB (3x3 row-major).
 *     Use this at the END of the pipeline to convert ProPhoto working space back
 *     to display sRGB (still linear — apply sRGB gamma encode afterwards).
 *
 * Together these give the full "dual-DCP" bridge:
 *   cam_rgb → [calib] → ProPhoto → [styled kernel] → ProPhoto → [to_sRGB] → sRGB_linear
 *
 * Source-calibration selection:
 *   1. Use ForwardMatrix1 if present (DNG tag 50964).
 *      FM1 = cam_rgb → XYZ_D50 (under CalibrationIlluminant1).
 *   2. Else fall back to inverse(ColorMatrix1) (DNG tag 50721).
 *      CM1 = XYZ_D50 → cam_rgb, so its inverse is cam_rgb → XYZ_D50.
 *   3. Else return null (caller must handle gracefully).
 */
object SourceCalibrator {

    // XYZ_D50 -> ProPhoto_D50 (from AnyCam core/color.py XYZ_TO_PROPHOTO).
    private val XYZ_TO_PROPHOTO = floatArrayOf(
        0.8114f,  0.3467f, -0.0787f,
        -0.0984f, 1.1091f,  0.0216f,
        0.0160f,  0.0894f,  0.9748f,
    )

    // ProPhoto_D50 -> XYZ_D50: the exact inverse of XYZ_TO_PROPHOTO above.
    // The previous hand-rounded values were NOT the inverse (their product was a
    // ~1.05/1.03/1.00 diagonal), which lifted red by ~15% and made renderings
    // look yellow/warm whenever this DNG fallback matrix was used.
    private val PROPHOTO_TO_XYZ = floatArrayOf(
         1.1844678f, -0.3786441f,  0.1040176f,
         0.1056540f,  0.8694704f, -0.0107361f,
        -0.0291311f, -0.0735252f,  1.0251288f,
    )

    // XYZ_D65 -> linear sRGB (ITU-R BT.709 inverse).
    private val XYZ_D65_TO_SRGB = floatArrayOf(
         3.2406f, -1.5372f, -0.4986f,
        -0.9689f,  1.8758f,  0.0415f,
         0.0557f, -0.2040f,  1.0570f,
    )

    // Bradford adaptation: XYZ_D50 -> XYZ_D65.
    private val D50_TO_D65 = floatArrayOf(
        0.9555f, -0.0230f,  0.0631f,
       -0.0283f,  1.0099f,  0.0210f,
        0.0123f, -0.0205f,  1.3299f,
    )

    /**
     * ProPhoto_D50 -> linear sRGB. Use as the final stage of the pipeline,
     * after any styled kernel applied in ProPhoto space.
     *
     * Computed as: XYZ_D65_TO_SRGB @ D50_TO_D65 @ PROPHOTO_TO_XYZ
     */
    val PROPHOTO_TO_SRGB_LINEAR: FloatArray = matMul(
        XYZ_D65_TO_SRGB,
        matMul(D50_TO_D65, PROPHOTO_TO_XYZ),
    )

    /**
     * Builds the source calibration matrix from a DNG's metadata.
     *
     * @return row-major 3x3 (cam_rgb -> ProPhoto_D50), or null if the DNG
     *         has neither ForwardMatrix1 nor ColorMatrix1.
     */
    fun buildCalibrationMatrix(meta: DngMetadata): FloatArray? {
        // Priority 1: ForwardMatrix1 — directly gives cam_rgb -> XYZ_D50
        meta.forwardMatrix1?.let { fm1 ->
            if (fm1.size == 9 && isPlausibleMatrix(fm1)) {
                return matMul(XYZ_TO_PROPHOTO, fm1)
            }
        }
        // Priority 2: inverse(ColorMatrix1)
        meta.colorMatrix1?.let { cm1 ->
            if (cm1.size == 9) {
                val inv = invert3x3(cm1)
                if (inv != null && isPlausibleMatrix(inv)) {
                    return matMul(XYZ_TO_PROPHOTO, inv)
                }
            }
        }
        return null
    }

    /**
     * Builds the full "neutral render" matrix (cam_rgb -> linear sRGB) — i.e. what you'd
     * apply to convert sensor RGB straight to display-ready linear sRGB, with no stylization.
     * Used for the "original" half of the compare gesture.
     */
    fun buildNeutralDisplayMatrix(meta: DngMetadata): FloatArray? {
        val calib = buildCalibrationMatrix(meta) ?: return null
        return matMul(PROPHOTO_TO_SRGB_LINEAR, calib)
    }

    /**
     * Estimates the scene white point (CCT in Kelvin) from the DNG's as-shot white balance.
     *
     * `AsShotNeutral` is the camera-space neutral; multiplying it by the ForwardMatrix
     * (cam→XYZ D50) gives the scene white in XYZ. We adapt D50→D65, then read the
     * correlated colour temperature. Callers use this to pick the right OPPO CCM
     * trigger region instead of assuming a fixed 5500 K.
     *
     * @return finite CCT in [1500, 15000] K, or null when the file has no usable WB.
     */
    fun sceneCct(meta: DngMetadata): Float? {
        val n = meta.asShotNeutral ?: return null
        if (n.size < 3 || n.any { !it.isFinite() || it <= 0f }) return null
        val xyzD50: DoubleArray = run {
            val fm = meta.forwardMatrix1
            if (fm != null && fm.size == 9) {
                DoubleArray(3) { r ->
                    fm[r * 3].toDouble() * n[0] +
                        fm[r * 3 + 1].toDouble() * n[1] +
                        fm[r * 3 + 2].toDouble() * n[2]
                }
            } else {
                // ColorMatrix is XYZ→camera, so invert it to get camera→XYZ.
                val cm = meta.colorMatrix1 ?: return null
                val inv = invert3x3(cm) ?: return null
                DoubleArray(3) { r ->
                    inv[r * 3].toDouble() * n[0] +
                        inv[r * 3 + 1].toDouble() * n[1] +
                        inv[r * 3 + 2].toDouble() * n[2]
                }
            }
        }
        if (xyzD50.any { !it.isFinite() } || xyzD50[0] <= 0.0 || xyzD50[1] <= 0.0 || xyzD50[2] <= 0.0) {
            return null
        }
        val cat = ColorMath.catBradford(ColorMath.XYZ_D50, ColorMath.XYZ_D65)
        val xyzD65 = ColorMath.matVec(cat, xyzD50)
        val cct = ColorMath.cctAndDuv(xyzD65).first
        return if (cct.isFinite() && cct in 1500.0..15000.0) cct.toFloat() else null
    }

    // ---- Matrix helpers (row-major 3x3) ----

    /** C = A @ B */
    fun matMul(a: FloatArray, b: FloatArray): FloatArray {
        val r = FloatArray(9)
        for (i in 0..2) for (j in 0..2) {
            r[i * 3 + j] = a[i * 3] * b[j] + a[i * 3 + 1] * b[3 + j] + a[i * 3 + 2] * b[6 + j]
        }
        return r
    }

    /** Inverts a 3x3 row-major matrix. Returns null if singular. */
    fun invert3x3(m: FloatArray): FloatArray? {
        val a = m[0]; val b = m[1]; val c = m[2]
        val d = m[3]; val e = m[4]; val f = m[5]
        val g = m[6]; val h = m[7]; val i = m[8]

        val A = +(e * i - f * h)
        val B = -(d * i - f * g)
        val C = +(d * h - e * g)
        val det = a * A + b * B + c * C
        if (abs(det) < 1e-8f) return null
        val invDet = 1f / det
        return floatArrayOf(
            A * invDet, (c * h - b * i) * invDet, (b * f - c * e) * invDet,
            B * invDet, (a * i - c * g) * invDet, (c * d - a * f) * invDet,
            C * invDet, (b * g - a * h) * invDet, (a * e - b * d) * invDet,
        )
    }

    /**
     * Sanity check: a real ForwardMatrix has all-positive entries, each row sum
     * roughly in [0.5, 2.0]. Helps us reject corrupt DNG tag data.
     */
    private fun isPlausibleMatrix(m: FloatArray): Boolean {
        for (v in m) if (v.isNaN() || v.isInfinite()) return false
        for (row in 0..2) {
            var rowSum = 0f
            for (col in 0..2) rowSum += m[row * 3 + col]
            if (rowSum < 0.3f || rowSum > 3.0f) return false
        }
        return true
    }
}
