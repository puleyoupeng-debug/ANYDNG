package com.anycam.mobile.dcp

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.pow

/**
 * 2-D Adobe HueSatMap: forward application, precomputed inverse table and per-pixel inverse.
 *
 * Ported faithfully from `anycam/core/gpu.py` (`apply_hsm_t`, `build_inv_hsm_t`, `inverse_hsm_t`).
 * The DCP stores the table as a flat FLOAT array of length `hd*sd*3`; NumPy's C-order
 * `reshape(hd, sd, 3)` means element `[h, s, c]` lives at index `h*sd*3 + s*3 + c`, which is the
 * layout used here. The third axis is `(hue_offset_degrees, saturation_multiplier, value_multiplier)`.
 *
 * Hue is expressed on `[0, 6)` (six 60° sectors, like the upstream HSV), saturation on `[0, 1]`.
 * Pixel math is [Float] (single precision), matching the upstream `torch.float32` tensors.
 */
class HueSatMap(
    /** Flat table: index `h*sd*3 + s*3 + c`. */
    val table: FloatArray,
    val hd: Int,
    val sd: Int,
    /** ProfileHueSatMapEncoding == 1 means the table is applied in sRGB-gamma space. */
    val srgbEncoded: Boolean,
) {
    init {
        require(table.size == hd * sd * 3) {
            "HueSatMap table size ${table.size} != hd*sd*3 (${hd * sd * 3})"
        }
    }

    private fun cell(h: Int, s: Int, c: Int): Float {
        val hh = ((h % hd) + hd) % hd
        return table[hh * sd * 3 + s * 3 + c]
    }

    /** `x mod 6` in the Python sense, always in `[0, 6)`. */
    private fun mod6(x: Float): Float {
        val r = x % 6f
        return if (r < 0f) r + 6f else r
    }

    /** Bilinear lookup at `(h in [0,6), s in [0,1])`; writes `[dh, ms, mv]` into [out]. */
    fun lookupInto(h: Float, s: Float, out: FloatArray) {
        val hs = h * hd / 6f
        val ss = s * (sd - 1)
        val h0i = floor(hs.toDouble()).toInt()
        val hf = hs - h0i
        val h0 = ((h0i % hd) + hd) % hd
        val h1 = (h0 + 1) % hd
        val s0 = floor(ss.toDouble()).toInt().coerceIn(0, sd - 2)
        val sf = ss - s0
        val s1 = (s0 + 1).coerceAtMost(sd - 1)
        for (c in 0..2) {
            val v00 = cell(h0, s0, c)
            val v10 = cell(h1, s0, c)
            val v01 = cell(h0, s1, c)
            val v11 = cell(h1, s1, c)
            val a = v00 * (1f - hf) + v10 * hf
            val b = v01 * (1f - hf) + v11 * hf
            out[c] = a * (1f - sf) + b * sf
        }
    }

    fun lookup(h: Float, s: Float): FloatArray =
        FloatArray(3).also { lookupInto(h, s, it) }

    /** Blend this table with [other] by weight `w` (Double, converted to Float): `this*(1-w)+other*w`. */
    fun blend(other: HueSatMap, w: Double): HueSatMap {
        require(other.hd == hd && other.sd == sd) { "HueSatMap dims mismatch" }
        val wf = w.toFloat()
        val out = FloatArray(table.size)
        for (i in out.indices) out[i] = table[i] * (1f - wf) + other.table[i] * wf
        return HueSatMap(out, hd, sd, srgbEncoded)
    }

    // ---- HSV <-> RGB (scalar Float), matching gpu.py rgb_to_hsv_t / hsv_to_rgb_t ----

    private fun rgbToHsv(r: Float, g: Float, b: Float): FloatArray {
        val mx = maxOf(r, g, b)
        val mn = minOf(r, g, b)
        val d = mx - mn
        val ds = if (d > 1e-7f) d else 1f
        val h = when {
            d <= 1e-7f -> 0f
            mx == r -> mod6((g - b) / ds)
            mx == g -> (b - r) / ds + 2f
            else -> (r - g) / ds + 4f
        }
        val s = if (mx > 1e-7f) d / mx else 0f
        return floatArrayOf(h, s, mx)
    }

    private fun hsvToRgb(h: Float, s: Float, v: Float): FloatArray {
        val hh = mod6(h)
        val c = v * s
        val x = c * (1f - abs(hh % 2f - 1f))
        val m = v - c
        val i = floor(hh.toDouble()).toInt().coerceIn(0, 5)
        val r: Float; val g: Float; val b: Float
        when (i) {
            0 -> { r = c; g = x; b = 0f }
            1 -> { r = x; g = c; b = 0f }
            2 -> { r = 0f; g = c; b = x }
            3 -> { r = 0f; g = x; b = c }
            4 -> { r = x; g = 0f; b = c }
            else -> { r = c; g = 0f; b = x }
        }
        return floatArrayOf(r + m, g + m, b + m)
    }

    /** Linear -> sRGB encoding used by ProfileHueSatMapEncoding=1 (extended smoothly above 1). */
    private fun gammaDecode(v: Float): Float {
        if (!srgbEncoded) return v
        val c = maxOf(0f, v)
        return if (c <= 0.0031308f) c * 12.92f
        else 1.055f * c.coerceAtLeast(1e-9f).pow(1f / 2.4f) - 0.055f
    }

    /** sRGB -> linear inverse of [gammaDecode]. */
    private fun gammaEncode(v: Float): Float {
        if (!srgbEncoded) return v
        val c = maxOf(0f, v)
        return if (c <= 0.04045f) c / 12.92f
        else ((c + 0.055f) / 1.055f).coerceAtLeast(1e-9f).pow(2.4f)
    }

    /** Forward HueSatMap on linear ProPhoto RGB (in-place semantics: returns a new array). */
    fun forward(rgb: FloatArray): FloatArray {
        val p0 = gammaDecode(rgb[0])
        val p1 = gammaDecode(rgb[1])
        val p2 = gammaDecode(rgb[2])
        val hsv = rgbToHsv(p0, p1, p2)
        val m = lookup(hsv[0], hsv[1])
        val h2 = mod6(hsv[0] + m[0] * 6f / 360f)
        val s2 = (hsv[1] * m[1]).coerceIn(0f, 1f)
        val v2 = maxOf(0f, hsv[2] * m[2])
        val out = hsvToRgb(h2, s2, v2)
        if (srgbEncoded) for (i in 0..2) out[i] = gammaEncode(out[i])
        return out
    }

    // ---- Inverse HueSatMap ----

    companion object {
        /** Dimensions of the precomputed inverse table (matches gpu.py defaults). */
        const val HD_INV = 360
        const val SD_INV = 101
        private const val INV_BUILD_ROUNDS = 80
        private const val INV_POLISH_ROUNDS = 2
        private const val INV_FALLBACK_ROUNDS = 24
    }

    /**
     * Precompute a 2-D inverse HueSatMap table `(HD_INV, SD_INV, 3)` once per bridge, exactly as
     * `gpu.build_inv_hsm_t` (80 fixed-point rounds on the grid).
     */
    fun buildInverseTable(): FloatArray {
        val n = HD_INV * SD_INV
        val hg = FloatArray(n)
        val sg = FloatArray(n)
        for (hi in 0 until HD_INV) {
            for (si in 0 until SD_INV) {
                val idx = hi * SD_INV + si
                hg[idx] = hi * (6f / HD_INV)
                sg[idx] = si.toFloat() / (SD_INV - 1)
            }
        }
        val h1 = hg.copyOf()
        val s1 = sg.copyOf()
        val h = hg.copyOf()
        val s = sg.copyOf()
        val m = FloatArray(3)
        repeat(INV_BUILD_ROUNDS) {
            for (i in 0 until n) {
                lookupInto(h[i], s[i], m)
                h[i] = mod6(h1[i] - m[0] * 6f / 360f)
                s[i] = (s1[i] / maxOf(m[1], 1e-4f)).coerceIn(0f, 1f)
            }
        }
        val out = FloatArray(n * 3)
        for (i in 0 until n) {
            lookupInto(h[i], s[i], m)
            val dh = (mod6(h[i] - h1[i] + 3f) - 3f) * (360f / 6f)
            val ms = if (s1[i] > 1e-6f) s[i] / maxOf(s1[i], 1e-6f) else 1f / maxOf(m[1], 1e-4f)
            val mv = 1f / maxOf(m[2], 1e-4f)
            out[i * 3] = dh
            out[i * 3 + 1] = ms
            out[i * 3 + 2] = mv
        }
        return out
    }

    /**
     * Inverse HueSatMap on linear ProPhoto RGB.
     *
     * With a precomputed [invTable] (built by [buildInverseTable]): warm-start lookup + 2 polish
     * steps (the upstream default `inverse="table"` path). Without it: [INV_FALLBACK_ROUNDS] plain
     * fixed-point iterations (the upstream `inverse="iterate"` fallback).
     */
    fun inverse(rgb: FloatArray, invTable: FloatArray?): FloatArray {
        // Latest upstream fix: an sRGB-encoded HSM inverse must enter HSV in the
        // encoded domain and return to linear afterwards; treating it as gamma 2.2
        // shifts both hue/saturation and highlights.
        val c0 = gammaDecode(rgb[0])
        val c1 = gammaDecode(rgb[1])
        val c2 = gammaDecode(rgb[2])
        val hsv = rgbToHsv(c0, c1, c2)
        val h1 = hsv[0]; val s1 = hsv[1]; val v1 = hsv[2]
        val m = FloatArray(3)
        var h: Float
        var s: Float
        val nIters: Int
        if (invTable != null) {
            lookupInvInto(invTable, h1, s1, m)
            h = mod6(h1 + m[0] * 6f / 360f)
            s = (s1 * m[1]).coerceIn(0f, 1f)
            nIters = INV_POLISH_ROUNDS
        } else {
            h = h1
            s = s1
            nIters = INV_FALLBACK_ROUNDS
        }
        repeat(nIters) {
            lookupInto(h, s, m)
            h = mod6(h1 - m[0] * 6f / 360f)
            s = (s1 / maxOf(m[1], 1e-4f)).coerceIn(0f, 1f)
        }
        lookupInto(h, s, m)
        val out = hsvToRgb(h, s, v1 / maxOf(m[2], 1e-4f))
        if (srgbEncoded) for (i in 0..2) out[i] = gammaEncode(out[i])
        return out
    }

    private fun lookupInvInto(invTable: FloatArray, h: Float, s: Float, out: FloatArray) {
        val hs = h * HD_INV / 6f
        val ss = s * (SD_INV - 1)
        val h0i = floor(hs.toDouble()).toInt()
        val hf = hs - h0i
        val h0 = ((h0i % HD_INV) + HD_INV) % HD_INV
        val h1 = (h0 + 1) % HD_INV
        val s0 = floor(ss.toDouble()).toInt().coerceIn(0, SD_INV - 2)
        val sf = ss - s0
        val s1 = (s0 + 1).coerceAtMost(SD_INV - 1)
        for (c in 0..2) {
            val base = s0 * 3
            val v00 = invTable[h0 * SD_INV * 3 + base + c]
            val v10 = invTable[h1 * SD_INV * 3 + base + c]
            val base1 = s1 * 3
            val v01 = invTable[h0 * SD_INV * 3 + base1 + c]
            val v11 = invTable[h1 * SD_INV * 3 + base1 + c]
            val a = v00 * (1f - hf) + v10 * hf
            val b = v01 * (1f - hf) + v11 * hf
            out[c] = a * (1f - sf) + b * sf
        }
    }
}
