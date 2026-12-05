package com.anycam.mobile.oppo

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Decoded OPPO Find X9 Ultra Master Mode look asset (oppo_master.bin).
 *
 * Pure data + the handful of scalar math routines lifted verbatim from
 * `anycam/engines/oppo.py`. Nothing here depends on Android, so the model and
 * its interpolation logic can be exercised from plain JVM unit tests.
 *
 * Binary/layout mirror (see oppo.py `decode_oppo_bin`):
 *   builtin    : 65536 x f32   ProProc builtin gamma (linear [0,1] -> code [0, cap])
 *   tonecurve  :  1024 x f32   HDRTransform tone curve (HLG code [0,1] -> luma)
 *   lmt        : (6, 3, 64, 64, 64) x f16   X9U LMTLut0..5 (TriggerBIN selector)
 *   sc         : (9, 3, 16, 16, 16) x f16   Master Saturation/Contrast 3x3 grid
 *   cwcm       : (9, 3, 16, 16, 16) x f16   Cool/Warm + Cyan/Magenta 3x3 grid
 *   x8u        : (4, 3, 64, 64, 64) x f16   Find X8 Ultra LMTs (2 lux x cool/warm)
 *   x7u        : (3, 64, 64, 64)     x f16   Find X7 Ultra single master LMT
 *
 * All flat arrays are stored C-order with the channel then (B, G, R) lattice
 * innermost, exactly matching numpy's reshape in the upstream decoder.
 */
class OppoMaster internal constructor(
    val cap: Float,
    val luxThr: Float,
    val greyLin: Float,
    val greyCode: Float,
    val ccmRegions: List<CcmRegion>,
    val trigX: FloatArray,
    val trigY: FloatArray,
    val builtin: FloatArray,
    val tonecurve: FloatArray,
    val lmt: FloatArray,
    val sc: FloatArray,
    val cwcm: FloatArray,
    val x8u: FloatArray,
    val x7u: FloatArray,
) {
    init {
        require(builtin.size == BUILTIN_SIZE) { "builtin size ${builtin.size}" }
        require(tonecurve.size == TONECURVE_SIZE) { "tonecurve size ${tonecurve.size}" }
        require(lmt.size == N_LMT) { "lmt size ${lmt.size}" }
        require(sc.size == N_SC) { "sc size ${sc.size}" }
        require(cwcm.size == N_SC) { "cwcm size ${cwcm.size}" }
        require(x8u.size == N_X8) { "x8u size ${x8u.size}" }
        require(x7u.size == N_X7) { "x7u size ${x7u.size}" }
        require(trigX.size == 2)
        require(trigY.size == 4)
    }

    /** Distinct lux trigger regions, sorted ascending (lux_lo, lux_hi). */
    val luxBins: List<Pair<Float, Float>> =
        ccmRegions.map { it.luxLo to it.luxHi }.distinct().sortedBy { it.first }

    /** Distinct CCT trigger regions, sorted ascending (cct_lo, cct_hi). */
    val cctBins: List<Pair<Float, Float>> =
        ccmRegions.map { it.cctLo to it.cctHi }.distinct().sortedBy { it.first }

    private val ccmGrid: Map<Long, FloatArray> =
        ccmRegions.associate { key(it.luxLo, it.luxHi, it.cctLo, it.cctHi) to it.matrix }

    // ---------------------------------------------------------------- CCM
    /**
     * 2-D trigger-region bilinear interpolation of the X9U Master Mode CCM.
     * Mirrors `oppo.interpolate_ccm`: each axis independently resolves to one
     * region (or a blend between two adjacent regions when x falls in a gap),
     * then the four surrounding matrices are blended by the product of weights.
     *
     * @return row-major 3x3 matrix (length 9).
     */
    fun interpolateCcm(lux: Float, cct: Float): FloatArray {
        val wl = interp1dRegions(lux, luxBins)
        val wc = interp1dRegions(cct, cctBins)
        val out = FloatArray(9)
        for ((il, fl) in wl) {
            val (llo, lhi) = luxBins[il]
            for ((ic, fc) in wc) {
                val (clo, chi) = cctBins[ic]
                val m = ccmGrid.getValue(key(llo, lhi, clo, chi))
                val w = fl * fc
                for (k in 0 until 9) out[k] += (m[k] * w).toFloat()
            }
        }
        return out
    }

    // ---------------------------------------------------------------- TriggerBIN
    /**
     * TriggerBIN 2x3 LMTLut0..5 bilinear weights from (avg_luma, bright/dark ratio).
     * Mirrors `oppo._trigger_lmt_weights` exactly, including the two plateaus:
     *   - ratio below trig_y[0]        -> wy = 0  (dark-branch slot 0/3)
     *   - ratio between trig_y[1..2]   -> wy = 1  (middle-branch slot 1/4)
     *   - ratio above trig_y[3]        -> wy = 2  (fc = 1 -> slot 2/5)
     */
    fun triggerLmtWeights(avgLuma: Float, ratio: Float): FloatArray {
        val x = avgLuma * 10.0f + 0.5f
        val y = ratio * 10.0f + 0.5f
        val x0 = trigX[0]
        val x1 = trigX[1]
        val wx = ((x - x0) / (x1 - x0)).coerceIn(0.0f, 1.0f)

        val y0 = trigY[0]; val y1 = trigY[1]; val y2 = trigY[2]; val y3 = trigY[3]
        val wy = when {
            y <= y0 -> 0.0f
            y < y1 -> (y - y0) / (y1 - y0)
            y <= y2 -> 1.0f
            y < y3 -> 1.0f + (y - y2) / (y3 - y2)
            else -> 2.0f
        }

        val c0 = min(floor(wy).toInt(), 1)
        val fc = wy - c0
        val w = FloatArray(6)
        w[c0] = (1.0f - wx) * (1.0f - fc)
        w[c0 + 1] = (1.0f - wx) * fc
        w[3 + c0] = wx * (1.0f - fc)
        w[3 + c0 + 1] = wx * fc
        return w
    }

    // ---------------------------------------------------------------- builtin gamma
    /** ProProc builtin gamma lookup: linear [0,1] -> code [0, cap]. Linear interp. */
    fun builtinAt(x: Float): Float {
        if (x <= 0.0f) return builtin[0]
        if (x >= 1.0f) return builtin[BUILTIN_SIZE - 1]
        val pos = x * (BUILTIN_SIZE - 1).toFloat()
        val i0 = pos.toInt()
        val i1 = min(i0 + 1, BUILTIN_SIZE - 1)
        val f = pos - i0
        return builtin[i0] * (1.0f - f) + builtin[i1] * f
    }

    /** tonecurve lookup: HLG code [0,1] -> luma (nearest index, matches upstream floor). */
    fun tonecurveAt(code: Float): Float {
        val i = (code * 1023.0f + 0.5f).toInt().coerceIn(0, 1023)
        return tonecurve[i]
    }

    // ---------------------------------------------------------------- LMT slot mapping
    /**
     * Reads one lattice value out of the 6-slot LMT set for [look].
     * Slot layout (per `_x8u_slots` / `slots` in oppo.py):
     *   x9u : slot s -> lmt[s]
     *   x8u : [cool0, mix0, warm0, cool1, mix1, warm1] where
     *            mix_e = (1-X8U_MIDDLE)*cool_e + X8U_MIDDLE*warm_e
     *   x7u : every slot == x7u (the single Find X7 Ultra master LMT, no TriggerBIN)
     */
    fun lmtSlotValue(look: String, slot: Int, ch: Int, b: Int, g: Int, r: Int): Float {
        return when (look) {
            "x9u" -> lmt[lmtIdx(slot, ch, b, g, r)]
            "x8u" -> {
                val e = slot / 3
                val sub = slot % 3
                val cool = x8u[x8Idx(2 * e, ch, b, g, r)]
                val warm = x8u[x8Idx(2 * e + 1, ch, b, g, r)]
                when (sub) {
                    0 -> cool
                    2 -> warm
                    else -> (1.0f - X8U_MIDDLE) * cool + X8U_MIDDLE * warm
                }
            }
            "x7u" -> x7u[x7Idx(ch, b, g, r)]
            else -> throw IllegalArgumentException("Unknown oppo look: $look")
        }
    }

    /** Number of LMT slots (always 6 for every supported look). */
    val lmtSlotCount: Int get() = 6

    companion object {
        const val BUILTIN_SIZE = 65536
        const val TONECURVE_SIZE = 1024
        const val LUT64 = 64
        const val LUT16 = 16
        const val N_LMT = 6 * 3 * LUT64 * LUT64 * LUT64
        const val N_SC = 9 * 3 * LUT16 * LUT16 * LUT16
        const val N_X8 = 4 * 3 * LUT64 * LUT64 * LUT64
        const val N_X7 = 3 * LUT64 * LUT64 * LUT64

        const val X8U_MIDDLE = 0.591f

        // Flat array index helpers (C-order: (slot, ch, B, G, R)).
        fun lmtIdx(slot: Int, ch: Int, b: Int, g: Int, r: Int): Int =
            ((((slot * 3 + ch) * LUT64 + b) * LUT64 + g) * LUT64 + r)

        fun scIdx(slot: Int, ch: Int, b: Int, g: Int, r: Int): Int =
            ((((slot * 3 + ch) * LUT16 + b) * LUT16 + g) * LUT16 + r)

        fun x8Idx(slot: Int, ch: Int, b: Int, g: Int, r: Int): Int =
            ((((slot * 3 + ch) * LUT64 + b) * LUT64 + g) * LUT64 + r)

        fun x7Idx(ch: Int, b: Int, g: Int, r: Int): Int =
            (((ch * LUT64 + b) * LUT64 + g) * LUT64 + r)

        private fun key(llo: Float, lhi: Float, clo: Float, chi: Float): Long =
            (llo.toRawBits().toLong() shl 48) or
                (lhi.toRawBits().toLong() shl 32) or
                (clo.toRawBits().toLong() shl 16) or
                (chi.toRawBits().toLong() and 0xFFFFL)
    }
}

/** One X9U Master Mode CCM trigger region: a 3x3 matrix valid for lux∈[luxLo,luxHi], cct∈[cctLo,cctHi]. */
data class CcmRegion(
    val luxLo: Float,
    val luxHi: Float,
    val cctLo: Float,
    val cctHi: Float,
    /** Row-major 3x3 (length 9). */
    val matrix: FloatArray,
) {
    override fun equals(other: Any?): Boolean =
        other is CcmRegion && luxLo == other.luxLo && luxHi == other.luxHi &&
            cctLo == other.cctLo && cctHi == other.cctHi && matrix.contentEquals(other.matrix)

    override fun hashCode(): Int {
        var h = java.lang.Float.floatToIntBits(luxLo)
        h = 31 * h + java.lang.Float.floatToIntBits(luxHi)
        h = 31 * h + java.lang.Float.floatToIntBits(cctLo)
        h = 31 * h + java.lang.Float.floatToIntBits(cctHi)
        h = 31 * h + matrix.contentHashCode()
        return h
    }
}

/**
 * Disjoint Chromatix trigger-region weights for scalar [x] against a list of
 * [bounds] = (lo, hi) pairs. Mirrors `oppo._interp_1d_regions`.
 *
 * Returns a list of (regionIndex, weight). If x lands inside a region, weight 1
 * for that region only. If x falls in the gap between region i's hi and region
 * i+1's lo, the two neighbouring regions are blended linearly; gaps are not
 * extrapolated (x ≤ first hi -> region 0, x ≥ last lo -> last region).
 */
internal fun interp1dRegions(x: Float, bounds: List<Pair<Float, Float>>): List<Pair<Int, Float>> {
    if (x <= bounds[0].second) return listOf(0 to 1.0f)
    if (x >= bounds[bounds.size - 1].first) return listOf(bounds.size - 1 to 1.0f)
    for (i in bounds.indices) {
        val (lo, hi) = bounds[i]
        if (lo <= x && x <= hi) return listOf(i to 1.0f)
        if (i + 1 < bounds.size && hi < x && x < bounds[i + 1].first) {
            val w = (x - hi) / (bounds[i + 1].first - hi)
            return listOf(i to (1.0f - w), i + 1 to w)
        }
    }
    return listOf(bounds.size - 1 to 1.0f)
}

// ---- small 3x3 row-major matrix helpers (kept local so this file is Android-free) ----

internal fun matMul3(a: FloatArray, b: FloatArray): FloatArray {
    val r = FloatArray(9)
    for (i in 0 until 3) for (j in 0 until 3) {
        r[i * 3 + j] = a[i * 3] * b[j] + a[i * 3 + 1] * b[3 + j] + a[i * 3 + 2] * b[6 + j]
    }
    return r
}

internal fun invert3(m: FloatArray): FloatArray? {
    val a = m[0]; val b = m[1]; val c = m[2]
    val d = m[3]; val e = m[4]; val f = m[5]
    val g = m[6]; val h = m[7]; val i = m[8]
    val A = (e * i - f * h)
    val B = -(d * i - f * g)
    val C = (d * h - e * g)
    val det = a * A + b * B + c * C
    if (det == 0f || det.isNaN()) return null
    val invDet = 1.0f / det
    return floatArrayOf(
        A * invDet, (c * h - b * i) * invDet, (b * f - c * e) * invDet,
        B * invDet, (a * i - c * g) * invDet, (c * d - a * f) * invDet,
        C * invDet, (b * g - a * h) * invDet, (a * e - b * d) * invDet,
    )
}

/** Clamp helper used throughout the port (Kotlin's coerceIn is fine; this is for readability). */
internal fun clampf(v: Float, lo: Float, hi: Float): Float =
    if (v < lo) lo else if (v > hi) hi else v

internal fun maxf(a: Float, b: Float): Float = max(a, b)
internal fun minf(a: Float, b: Float): Float = min(a, b)
