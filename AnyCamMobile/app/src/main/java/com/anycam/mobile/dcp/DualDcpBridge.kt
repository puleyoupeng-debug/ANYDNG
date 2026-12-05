package com.anycam.mobile.dcp

/**
 * Same-calibrator dual-DCP bridge: source Adobe Standard -> linear ProPhoto D50 -> target Adobe
 * Standard raw. Faithful port of `anycam/core/bridge.py:DualDcpBridge`.
 *
 * The bridge meets at one scene white [whiteScene] (XYZ, Y=1): the source ForwardMatrix + HueSatMap
 * map the frame into ProPhoto D50, the target HueSatMap (inverted) + ForwardMatrix map it back into
 * target camera raw. Both ends use the same white so the calibrator's processing cancels.
 */
object DualDcpBridge {

    /**
     * Neutral exposure factor. Upstream computes `k` per-frame from the source/target baseline
     * exposure (`bridge.py` just multiplies the final raw by `k`); with no exposure adjustment the
     * identity value is 1.0, which is what a pure matrix test uses.
     */
    const val DEFAULT_K: Float = 1.0f

    /** `m * v` for a row-major 3x3 [FloatArray] and a 3-vector (column-vector convention). */
    private fun matVec(m: FloatArray, v: FloatArray): FloatArray =
        floatArrayOf(
            m[0] * v[0] + m[1] * v[1] + m[2] * v[2],
            m[3] * v[0] + m[4] * v[1] + m[5] * v[2],
            m[6] * v[0] + m[7] * v[1] + m[8] * v[2],
        )

    private fun toDouble(v: FloatArray): DoubleArray = DoubleArray(v.size) { v[it].toDouble() }
    private fun toFloat(v: DoubleArray): FloatArray = FloatArray(v.size) { v[it].toFloat() }

    /**
     * Combined 3x3 matrix `cam_src -> cam_dst` (row-major) for the HSM-free path, including the
     * exposure factor [k]: `k * (m_from_pp_dst) * (m_to_pp_src)`. When `src == dst` and `k == 1`
     * this is the identity (the forward and inverse scene matrices cancel exactly).
     *
     * @param whiteScene scene white in XYZ (Y=1).
     */
    fun buildMatrix(
        src: DcpProfile,
        dst: DcpProfile,
        whiteScene: FloatArray,
        k: Float = DEFAULT_K,
    ): FloatArray {
        val ws = toDouble(whiteScene)
        val mToPp = src.toSceneParams(ws).first
        val mFromPp = dst.fromSceneParams(ws).first
        val combined = ColorMath.matMul(mFromPp, mToPp)
        val kd = k.toDouble()
        return FloatArray(9) { (combined[it] * kd).toFloat() }
    }

    /**
     * Per-pixel transform `source camera RGB -> target camera raw`.
     *
     * Pipeline (matches `DualDcpBridge.__call__`):
     *   1. `pp = clamp(m_to_pp_src * c, min = 0)`
     *   2. if [useHsm] and `src.hsm != null`: `pp = src.hsm.forward(pp)`
     *   3. if [useHsm] and `dst.hsm != null`: `pp = dst.hsm.inverse(pp)` (precomputed inverse table)
     *      — a side missing an HSM falls back to its matrix (steps 1 / 4 only)
     *   4. `return k * (m_from_pp_dst * pp)`
     */
    fun create(
        src: DcpProfile,
        dst: DcpProfile,
        whiteScene: FloatArray,
        k: Float = DEFAULT_K,
        useHsm: Boolean,
    ): (FloatArray) -> FloatArray {
        val ws = toDouble(whiteScene)
        val toPp = src.toSceneParams(ws)
        val fromPp = dst.fromSceneParams(ws)
        val mToPp = toFloat(toPp.first)
        val mFromPp = toFloat(fromPp.first)
        val srcHsm = if (useHsm) toPp.second else null
        val dstHsm = if (useHsm) fromPp.second else null
        val dstInv = dstHsm?.buildInverseTable()

        return { c: FloatArray ->
            var pp = matVec(mToPp, c)
            if (pp[0] < 0f) pp[0] = 0f
            if (pp[1] < 0f) pp[1] = 0f
            if (pp[2] < 0f) pp[2] = 0f
            if (srcHsm != null) pp = srcHsm.forward(pp)
            if (dstHsm != null) pp = dstHsm.inverse(pp, dstInv)
            val out = matVec(mFromPp, pp)
            out[0] *= k; out[1] *= k; out[2] *= k
            out
        }
    }
}
