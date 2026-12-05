package com.anycam.mobile.dcp

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Colour constants, chromatic adaptation and CIE 1960 (CCT, Duv) math, ported faithfully from
 * `anycam/core/color.py`. All 3x3 matrices are row-major [m00,m01,m02, m10,m11,m12, m20,m21,m22]
 * and act on column vectors (`matVec(m, v)` computes `m * v`).
 *
 * Internal math is done in [Double] to stay faithful to the upstream NumPy (float64) reference;
 * callers convert to [Float] at the boundaries (Android CPU pixels and stored profile arrays).
 */
object ColorMath {

    // ---- Reference matrices (row-major) ----

    val PROPHOTO_TO_XYZ: DoubleArray = doubleArrayOf(
        0.7976749, 0.1351917, 0.0313534,
        0.2880402, 0.7118741, 0.0000857,
        0.0000000, 0.0000000, 0.8252100,
    )

    /** `XYZ_TO_PROPHOTO = inv(PROPHOTO_TO_XYZ)` — computed once at class load. */
    val XYZ_TO_PROPHOTO: DoubleArray = matInverse(PROPHOTO_TO_XYZ)

    val XYZ_D65: DoubleArray = doubleArrayOf(0.95047, 1.0, 1.08883)
    val XYZ_D50: DoubleArray = doubleArrayOf(0.9642, 1.0000, 0.8249)

    val BRADFORD: DoubleArray = doubleArrayOf(
        0.8951, 0.2664, -0.1614,
        -0.7502, 1.7135, 0.0367,
        0.0389, -0.0685, 1.0296,
    )
    val BRADFORD_INV: DoubleArray = matInverse(BRADFORD)

    // DNG CalibrationIlluminant code -> CCT (Kelvin). Matches color.py ILLUM_T.
    // Codes 1..16 are the TIFF/EP illuminant values; 17..24 are the DNG extended set.
    // Without the low codes a "Daylight" (1) profile was silently treated as Standard A
    // (2856 K), a large white-balance error.
    val ILLUM_T: Map<Int, Double> = mapOf(
        // TIFF/EP illuminants
        1 to 5500.0,   // Daylight
        2 to 4230.0,   // Fluorescent
        3 to 2856.0,   // Tungsten
        4 to 5500.0,   // Flash
        5 to 5500.0,   // Fine weather
        6 to 6500.0,   // Cloudy weather
        7 to 7500.0,   // Shade
        8 to 5000.0,   // Daylight fluorescent
        9 to 6500.0,   // Day white fluorescent
        10 to 2856.0,  // Standard light A
        11 to 4874.0,  // Standard light B
        12 to 6774.0,  // Standard light C
        13 to 5503.0,  // D55
        14 to 6504.0,  // D65
        15 to 7504.0,  // D75
        16 to 5003.0,  // D50
        // DNG extended illuminants
        17 to 2856.0, 21 to 6504.0, 19 to 6774.0, 20 to 5503.0,
        23 to 5003.0, 24 to 3200.0, 18 to 4874.0, 22 to 7504.0,
    )

    // ---- CIE 1960 Planckian locus lookup (Kim et al. cubic fit), dense in mired ----
    //
    // Mirrors color.py:
    //   _MIRED = linspace(1e6/25000, 1e6/1667, 20001)
    //   _T = 1e6 / _MIRED
    //   _PU / _PV = the rational cubic fits
    private const val PLANCK_N = 20001
    private val _T: DoubleArray
    private val _PU: DoubleArray
    private val _PV: DoubleArray

    init {
        val start = 1e6 / 25000.0
        val stop = 1e6 / 1667.0
        _T = DoubleArray(PLANCK_N)
        _PU = DoubleArray(PLANCK_N)
        _PV = DoubleArray(PLANCK_N)
        for (i in 0 until PLANCK_N) {
            val mired = start + (stop - start) * i / (PLANCK_N - 1)
            val t = 1e6 / mired
            _T[i] = t
            _PU[i] = (0.860117757 + 1.54118254e-4 * t + 1.28641212e-7 * t * t) /
                (1.0 + 8.42420235e-4 * t + 7.08145163e-7 * t * t)
            _PV[i] = (0.317398726 + 4.22806245e-5 * t + 4.20481691e-8 * t * t) /
                (1.0 - 2.89741816e-5 * t + 1.61456053e-7 * t * t)
        }
    }

    // ---- 3x3 matrix helpers (row-major DoubleArray(9)) ----

    fun matMul(a: DoubleArray, b: DoubleArray): DoubleArray {
        val out = DoubleArray(9)
        for (r in 0..2) {
            for (c in 0..2) {
                var s = 0.0
                for (k in 0..2) s += a[r * 3 + k] * b[k * 3 + c]
                out[r * 3 + c] = s
            }
        }
        return out
    }

    /** `m * v` (column vector). */
    fun matVec(m: DoubleArray, v: DoubleArray): DoubleArray {
        return doubleArrayOf(
            m[0] * v[0] + m[1] * v[1] + m[2] * v[2],
            m[3] * v[0] + m[4] * v[1] + m[5] * v[2],
            m[6] * v[0] + m[7] * v[1] + m[8] * v[2],
        )
    }

    fun matDiag(v: DoubleArray): DoubleArray =
        doubleArrayOf(v[0], 0.0, 0.0, 0.0, v[1], 0.0, 0.0, 0.0, v[2])

    /** Inverse of a 3x3 matrix via adjugate / determinant. */
    fun matInverse(m: DoubleArray): DoubleArray {
        val a00 = m[0]; val a01 = m[1]; val a02 = m[2]
        val a10 = m[3]; val a11 = m[4]; val a12 = m[5]
        val a20 = m[6]; val a21 = m[7]; val a22 = m[8]
        val b01 = a22 * a11 - a12 * a21
        val b11 = -a22 * a10 + a12 * a20
        val b21 = a21 * a10 - a11 * a20
        val det = a00 * b01 + a01 * b11 + a02 * b21
        val invDet = 1.0 / det
        return doubleArrayOf(
            b01 * invDet,
            (a02 * a21 - a22 * a01) * invDet,
            (a12 * a01 - a02 * a11) * invDet,
            b11 * invDet,
            (a22 * a00 - a02 * a20) * invDet,
            (a02 * a10 - a12 * a00) * invDet,
            b21 * invDet,
            (a01 * a20 - a21 * a00) * invDet,
            (a11 * a00 - a01 * a10) * invDet,
        )
    }

    /** Elementwise `a*(1-w) + b*w`. */
    fun mix(a: DoubleArray, b: DoubleArray, w: Double): DoubleArray {
        val out = DoubleArray(a.size)
        for (i in out.indices) out[i] = a[i] * (1.0 - w) + b[i] * w
        return out
    }

    /** Convenience overload mixing two [FloatArray] profile matrices into a [DoubleArray]. */
    fun mix(a: FloatArray, b: FloatArray, w: Double): DoubleArray {
        val out = DoubleArray(a.size)
        for (i in out.indices) out[i] = a[i] * (1.0 - w) + b[i] * w
        return out
    }

    // ---- Chromatic adaptation ----

    /** Bradford CAT matrix mapping XYZ under [src] white to XYZ under [dst] white. */
    fun catBradford(src: DoubleArray, dst: DoubleArray): DoubleArray {
        val s = matVec(BRADFORD, src)
        val d = matVec(BRADFORD, dst)
        val diag = matDiag(doubleArrayOf(d[0] / s[0], d[1] / s[1], d[2] / s[2]))
        return matMul(BRADFORD_INV, matMul(diag, BRADFORD))
    }

    // ---- CCT / Duv ----

    /**
     * Correlated colour temperature (nearest Planckian point in CIE 1960 uv) and signed Duv.
     * Faithful to `color.cct_duv`.
     */
    fun cctAndDuv(xyz: DoubleArray): Pair<Double, Double> {
        val denom = max(1e-12, xyz[0] + 15.0 * xyz[1] + 3.0 * xyz[2])
        val u = 4.0 * xyz[0] / denom
        val v = 6.0 * xyz[1] / denom
        var bestI = 0
        var bestD = Double.POSITIVE_INFINITY
        for (i in 0 until PLANCK_N) {
            val du = _PU[i] - u
            val dv = _PV[i] - v
            val dist = du * du + dv * dv
            if (dist < bestD) { bestD = dist; bestI = i }
        }
        val duv = kotlin.math.sign(v - _PV[bestI]) * hypot(u - _PU[bestI], v - _PV[bestI])
        return _T[bestI] to duv
    }

    /** Convert (CCT, Duv) in CIE 1960 uv into CIE XYZ (Y=1.0). Faithful to `color.white_xyz_from_cct_duv`. */
    fun whiteXyzFromCctDuv(cct: Double, duv: Double = 0.0): DoubleArray {
        val tc = cct.coerceIn(_T[PLANCK_N - 1], _T[0])
        var bestI = 0
        var bestD = Double.POSITIVE_INFINITY
        for (i in 0 until PLANCK_N) {
            val d = abs(_T[i] - tc)
            if (d < bestD) { bestD = d; bestI = i }
        }
        val u0 = _PU[bestI]
        val v0 = _PV[bestI]
        val iLo = max(0, bestI - 1)
        val iHi = min(PLANCK_N - 1, bestI + 1)
        val tu = _PU[iHi] - _PU[iLo]
        val tv = _PV[iHi] - _PV[iLo]
        var nu = -tv
        var nv = tu
        val nLen = max(1e-12, hypot(nu, nv))
        nu /= nLen; nv /= nLen
        if (nv < 0) { nu = -nu; nv = -nv }
        val u = u0 + duv * nu
        val v = v0 + duv * nv
        val d = 2.0 * u - 8.0 * v + 4.0
        val x = 3.0 * u / d
        val y = 2.0 * v / d
        return doubleArrayOf(x / y, 1.0, (1.0 - x - y) / y)
    }
}
