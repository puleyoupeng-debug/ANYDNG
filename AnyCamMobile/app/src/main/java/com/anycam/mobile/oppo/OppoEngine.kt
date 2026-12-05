package com.anycam.mobile.oppo

import android.content.Context
import android.graphics.Bitmap
import com.anycam.mobile.color.RowSink
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * OPPO Find X9 Ultra Master Mode rendering engine.
 *
 * Faithful CPU port of `anycam/engines/oppo.py`. The upstream source → X9U
 * dual-DCP bridge is adapted to this app's input contract: [neutralDisplay] is
 * the source-camera → linear-sRGB (D65) calibration matrix, so the bridge's
 * source half is already supplied; the target half (linear sRGB → X9U camera
 * raw) is reconstructed from the X9U Adobe Standard DCP ForwardMatrix and
 * interpolated by scene CCT. Everything else (CCM region interpolation, ProProc
 * builtin gamma + lux chroma blend, LMT TriggerBIN selection, SC/CWCM compose,
 * HDRTransform processMasterV2 local-affine tonemap, GainMap) is ported
 * verbatim.
 */

data class OppoParams(
    val look: String = "x9u",
    val lmt: Int = -1,
    val tone: Float = 0f,
    val saturation: Float = 0f,
    val warmth: Float = 0f,
    val tint: Float = 0f,
    val lux: Float = 200f,
    val exposure: Float = 0f,
    val temperature: Float = 0f,
    val strength: Float = 1f,
)

data class OppoUltraHdr(val sdr: Bitmap, val gainMap: Bitmap)

object OppoEngine {
    @Volatile
    private var master: OppoMaster? = null

    val isReady: Boolean get() = master != null

    fun load(context: Context) {
        if (master != null) return
        val bytes = context.assets.open("oppo/oppo_master.bin").use { it.readBytes() }
        master = OppoMasterDecoder.decode(bytes)
    }

    // ----------------------------------------------------------- public API
    fun renderHlgRows16(
        rgb16: ShortArray, width: Int, height: Int,
        neutralDisplay: FloatArray?, params: OppoParams, sink: RowSink,
    ) {
        val m = master ?: return
        val ctx = prepare(m, rgb16, width, height, neutralDisplay, params)
        val lut = composeBasicToneLut(m, params, ctx.lmtWeights)
        val row = ShortArray(width * 3)
        for (y in 0 until height) {
            applyLutToRow(ctx.code, width, y, lut, ctx.hlgBuf)
            // strength blend: full HLG vs a neutral linear-sRGB -> P3 -> HLG pass
            encodeHlgRow(ctx, y, params.strength, row)
            sink.onRow(y, row)
        }
    }

    fun renderSdrRows16(
        rgb16: ShortArray, width: Int, height: Int,
        neutralDisplay: FloatArray?, params: OppoParams, sink: RowSink,
    ) {
        val m = master ?: return
        val ctx = prepare(m, rgb16, width, height, neutralDisplay, params)
        val lut = composeBasicToneLut(m, params, ctx.lmtWeights)
        computeHlg(ctx, lut)
        val coef = runHdrTransform(m, ctx)
        val row = ShortArray(width * 3)
        for (y in 0 until height) {
            applySdrRow(ctx, coef, y, params.strength, row)
            sink.onRow(y, row)
        }
    }

    fun renderUltraHdr(
        rgb16: ShortArray, width: Int, height: Int,
        neutralDisplay: FloatArray?, params: OppoParams,
    ): OppoUltraHdr {
        val m = master ?: error("OppoEngine not loaded; call load() first")
        val ctx = prepare(m, rgb16, width, height, neutralDisplay, params)
        val lut = composeBasicToneLut(m, params, ctx.lmtWeights)
        computeHlg(ctx, lut)
        val coef = runHdrTransform(m, ctx)

        val sdrBmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val gh = max(1, height / 2)
        val gw = max(1, width / 2)
        val gmBmp = Bitmap.createBitmap(gw, gh, Bitmap.Config.ARGB_8888)
        val sdrPixels = IntArray(width * height)
        val gmPixels = IntArray(gw * gh)

        // accumulators for 2x2 gain map (linear sRGB)
        val hdrAvg = FloatArray(gw * gh * 3)
        val sdrAvg = FloatArray(gw * gh * 3)
        val cnt = IntArray(gw * gh)

        val sdrRow = FloatArray(width * 3)
        for (y in 0 until height) {
            applySdrRowFloat(ctx, coef, y, sdrRow) // sdr_p3 sRGB-OETF Display P3 in [0,1]
            for (x in 0 until width) {
                val o = (y * width + x) * 3
                val r = sdrRow[o].coerceIn(0f, 1f)
                val g = sdrRow[o + 1].coerceIn(0f, 1f)
                val b = sdrRow[o + 2].coerceIn(0f, 1f)
                // strength blend toward neutral sRGB base
                val nr = ctx.neutralSdrAt(x, y)
                val ng = ctx.neutralSdrAt(x, y, 1)
                val nb = ctx.neutralSdrAt(x, y, 2)
                val s = params.strength
                val fr = (s * r + (1f - s) * nr).coerceIn(0f, 1f)
                val fg = (s * g + (1f - s) * ng).coerceIn(0f, 1f)
                val fb = (s * b + (1f - s) * nb).coerceIn(0f, 1f)
                sdrPixels[y * width + x] = rgbToInt(fr, fg, fb)

                // gain map accumulation: convert sdr_p3 and hlg to linear sRGB, 2x2 average
                val gy = y / 2
                val gx = x / 2
                if (gy < gh && gx < gw) {
                    // linear sRGB from SDR base
                    val slR = srgbEotf(fr); val slG = srgbEotf(fg); val slB = srgbEotf(fb)
                    val (sl2r, sl2g, sl2b) = mulMat3(P3_TO_SRGB, slR, slG, slB)
                    // hlg -> hdr linear P3 -> linear sRGB
                    val ho = (y * width + x) * 3
                    val hdrLinP3 = hlgToHdrLinear(ctx.hlgBuf[ho], ctx.hlgBuf[ho + 1], ctx.hlgBuf[ho + 2])
                    val (hlr, hlg2, hlb) = mulMat3(P3_TO_SRGB, hdrLinP3[0], hdrLinP3[1], hdrLinP3[2])
                    val gi = (gy * gw + gx) * 3
                    hdrAvg[gi] += hlr; hdrAvg[gi + 1] += hlg2; hdrAvg[gi + 2] += hlb
                    sdrAvg[gi] += sl2r.coerceAtLeast(0f)  // clamp negatives only, no upper clamp
                    sdrAvg[gi + 1] += sl2g.coerceAtLeast(0f)
                    sdrAvg[gi + 2] += sl2b.coerceAtLeast(0f)
                    cnt[gy * gw + gx]++
                }
            }
        }
        for (i in 0 until gw * gh) {
            val c = if (cnt[i] == 0) 1 else cnt[i]
            val gi = i * 3
            for (k in 0 until 3) {
                val ha = hdrAvg[gi + k] / c
                val sa = (sdrAvg[gi + k] / c).coerceAtLeast(1e-6f)
                val ratio = (ha / sa).coerceAtLeast(1e-6f)
                val gain = (ln(ratio) / LN5).coerceIn(0f, 1f) * params.strength
                gmPixels[i] = rgbToInt(gain, gain, gain)
            }
        }
        sdrBmp.setPixels(sdrPixels, 0, width, 0, 0, width, height)
        gmBmp.setPixels(gmPixels, 0, gw, 0, 0, gw, gh)
        return OppoUltraHdr(sdrBmp, gmBmp)
    }

    // ----------------------------------------------------------- internals
    private fun prepare(
        m: OppoMaster, rgb16: ShortArray, width: Int, height: Int,
        neutralDisplay: FloatArray?, params: OppoParams,
    ): RenderCtx {
        val nd = neutralDisplay ?: IDENTITY3
        // Pre-pass: estimate scene luminance mean + near-white from a coarse subsample.
        var sumL = 0.0
        var sumW = DoubleArray(3)
        var nW = 0
        var maxL = 0.0
        val step = maxOf(1, width / 128)
        var count = 0
        var y = 0
        while (y < height) {
            var x = 0
            while (x < width) {
                val cam = u16ToFloat3(rgb16, y, x, width)
                val (sr, sg, sb) = mulMat3(nd, cam[0], cam[1], cam[2])
                val l = 0.2126 * sr + 0.7152 * sg + 0.0722 * sb
                sumL += l
                count++
                if (l > maxL) maxL = l
                x += step
            }
            y += step
        }
        val meanL = if (count > 0) sumL / count else 0.18
        // second pass for near-white (luma > 0.6*max)
        y = 0
        while (y < height) {
            var x = 0
            while (x < width) {
                val cam = u16ToFloat3(rgb16, y, x, width)
                val (sr, sg, sb) = mulMat3(nd, cam[0], cam[1], cam[2])
                val l = 0.2126 * sr + 0.7152 * sg + 0.0722 * sb
                if (l > 0.6 * maxL && maxL > 1e-6) {
                    sumW[0] += sr; sumW[1] += sg; sumW[2] += sb; nW++
                }
                x += step
            }
            y += step
        }
        var wR: Float; var wG: Float; var wB: Float
        if (nW > 0) {
            wR = (sumW[0] / nW).toFloat(); wG = (sumW[1] / nW).toFloat(); wB = (sumW[2] / nW).toFloat()
        } else {
            // gray-world fallback
            wR = (sumW[0] / count).toFloat(); wG = (sumW[1] / count).toFloat(); wB = (sumW[2] / count).toFloat()
        }
        // CCT selection
        val cct = if (params.temperature > 0f) {
            val w = whiteSrgbFromCct(params.temperature)
            wR = w[0]; wG = w[1]; wB = w[2]
            params.temperature
        } else {
            mccamyCct(SRGB_TO_XYZ, wR, wG, wB)
        }
        // Bridge target half: linear sRGB (D65) -> X9U camera raw, interpolated by cct
        val srgbToX9u = srgbToX9uAt(cct)
        // WB gain (X9U cam neutral of scene white, green-normalized -> 1/n)
        val (wx, wy, wz) = mulMat3(srgbToX9u, wR, wG, wB)
        val gInv = if (wy != 0f) 1f / wy else 1f
        val nR = wx * gInv; val nG = 1f; val nB = wz * gInv
        val gainR = if (nR != 0f) 1f / nR else 1f
        val gainB = if (nB != 0f) 1f / nB else 1f
        // Exposure: map source mean luma to X9U grey_lin (18% grey reference), with user EV.
        var expGain = (m.greyLin / max(meanL, 1e-6).toFloat()) * (2.0.pow(params.exposure)).toFloat()
        expGain = expGain.coerceIn(0.05f, 20f)
        // Post matrix: ccm @ diag(gain), applied as (R*gainR, G, B*gainB) then ccm
        val ccm = m.interpolateCcm(params.lux, cct)
        val luxBlend = params.lux > m.luxThr
        val cap = m.cap

        // Pass 1: front-end -> code image (H*W*3), + subsample for TriggerBIN stats.
        val code = FloatArray(width * height * 3)
        // stats subsample (step 8) accumulators
        var subSumY = 0.0
        var subN = 0
        val subYList = ArrayList<Float>(2048)
        for (yy in 0 until height step 8) {
            for (xx in 0 until width step 8) {
                val cam = u16ToFloat3(rgb16, yy, xx, width)
                val (sr, sg, sb) = mulMat3(nd, cam[0], cam[1], cam[2])
                val codePx = frontEnd(sr * expGain, sg * expGain, sb * expGain, srgbToX9u, gainR, gainB, ccm, m, luxBlend, cap)
                val yl = codeToLinLuma(codePx[0], codePx[1], codePx[2], m.builtin)
                subYList.add(yl.toFloat())
                subSumY += yl; subN++
            }
        }
        val lmtWeights = if (params.lmt in 0..5) {
            val w = FloatArray(6); w[params.lmt] = 1f; w
        } else {
            computeTriggerWeights(m, subYList, subN)
        }

        // fill full code image
        for (yy in 0 until height) {
            for (xx in 0 until width) {
                val cam = u16ToFloat3(rgb16, yy, xx, width)
                val (sr, sg, sb) = mulMat3(nd, cam[0], cam[1], cam[2])
                val c = frontEnd(sr * expGain, sg * expGain, sb * expGain, srgbToX9u, gainR, gainB, ccm, m, luxBlend, cap)
                val o = (yy * width + xx) * 3
                code[o] = c[0]; code[o + 1] = c[1]; code[o + 2] = c[2]
            }
        }

        return RenderCtx(
            width = width, height = height,
            code = code, hlgBuf = FloatArray(width * height * 3),
            neutralDisplay = nd, expGain = expGain, rgb16 = rgb16,
            lmtWeights = lmtWeights, cct = cct,
        )
    }

    private fun frontEnd(
        sR: Float, sG: Float, sB: Float,
        srgbToX9u: FloatArray, gainR: Float, gainB: Float,
        ccm: FloatArray, m: OppoMaster, luxBlend: Boolean, cap: Float,
    ): FloatArray {
        val (xr, xg, xb) = mulMat3(srgbToX9u, sR, sG, sB)
        val wr = (if (xr > 0f) xr else 0f) * gainR
        val wg = if (xg > 0f) xg else 0f
        val wb = (if (xb > 0f) xb else 0f) * gainB
        val (lr, lg, lb) = mulMat3(ccm, wr, wg, wb)
        return encodeMain(lr, lg, lb, m.builtin, cap, luxBlend)
    }

    /** ProProc builtin gamma (+ optional lux>280 chroma blend). Mirrors `_encode_main_t`. */
    private fun encodeMain(lr: Float, lg: Float, lb: Float, builtin: FloatArray, cap: Float, luxBlend: Boolean): FloatArray {
        val cr = lr.coerceIn(0f, 1f); val cg = lg.coerceIn(0f, 1f); val cb = lb.coerceIn(0f, 1f)
        val ir = (cr * 65535f).toInt().coerceIn(0, 65535)
        val ig = (cg * 65535f).toInt().coerceIn(0, 65535)
        val ib = (cb * 65535f).toInt().coerceIn(0, 65535)
        val or0 = builtin[ir]; val og0 = builtin[ig]; val ob0 = builtin[ib]
        if (!luxBlend) {
            return floatArrayOf(min(or0, cap), min(og0, cap), min(ob0, cap))
        }
        // sort (lr, lg, lb) -> min, median
        val mn: Float; val md: Float
        if (lr <= lg && lr <= lb) { mn = lr; md = min(lg, lb) }
        else if (lg <= lr && lg <= lb) { mn = lg; md = min(lr, lb) }
        else { mn = lb; md = min(lr, lg) }
        val spread = (md - mn).coerceIn(0f, 1f) + 1e-9f
        fun wgtOf(v: Float): Float {
            val d2 = (1f - ((0.01f - v).coerceIn(0f, 0.01f)) * 90f).coerceIn(0f, 1f).pow(3f)
            return spread.pow(d2)
        }
        val wr = wgtOf(lr); val wg = wgtOf(lg); val wb = wgtOf(lb)
        val gray = 0.299f * cr + 0.587f * cg + 0.114f * cb
        val g1 = builtin[(gray * 65535f).toInt().coerceIn(0, 65535)]
        val grayG = gray.pow(1f / 2.2f).coerceIn(1e-9f, 1f)
        val gvR = (cr.pow(1f / 2.2f) * (g1 / grayG)).coerceIn(0f, 1f)
        val gvG = (cg.pow(1f / 2.2f) * (g1 / grayG)).coerceIn(0f, 1f)
        val gvB = (cb.pow(1f / 2.2f) * (g1 / grayG)).coerceIn(0f, 1f)
        return floatArrayOf(
            min(or0 * (1f - wr) + gvR * wr, cap),
            min(og0 * (1f - wg) + gvG * wg, cap),
            min(ob0 * (1f - wb) + gvB * wb, cap),
        )
    }

    /** Invert builtin gamma (code -> linear [0,1]) via np.interp semantics. */
    private fun codeToLinLuma(cr: Float, cg: Float, cb: Float, builtin: FloatArray): Double {
        val lr = interpCodeToLin(cr, builtin)
        val lg = interpCodeToLin(cg, builtin)
        val lb = interpCodeToLin(cb, builtin)
        return (0.299 * lr + 0.587 * lg + 0.114 * lb)
    }

    private fun computeTriggerWeights(m: OppoMaster, ys: List<Float>, n: Int): FloatArray {
        if (n == 0) return floatArrayOf(1f, 0f, 0f, 0f, 0f, 0f)
        val arr = ys.toFloatArray().also { it.sort() }
        val avgLuma = (arr.average().toFloat()) * 255f * (2.0.pow(X9U_BASELINE_EV)).toFloat()
        val qHi = percentile(arr, 97f)
        val qLo = percentile(arr, 30f)
        var brightSum = 0.0; var brightN = 0
        var darkSum = 0.0; var darkN = 0
        for (v in arr) {
            if (v >= qHi) { brightSum += v; brightN++ }
            if (v <= qLo) { darkSum += v; darkN++ }
        }
        val bright = if (brightN > 0) brightSum / brightN else qHi.toDouble()
        val dark = if (darkN > 0) darkSum / darkN else qLo.toDouble()
        val ratio = (bright / max(dark, 1e-4)).toFloat()
        return m.triggerLmtWeights(avgLuma, ratio)
    }

    private fun computeHlg(ctx: RenderCtx, lut: FloatArray) {
        for (y in 0 until ctx.height) {
            applyLutToRow(ctx.code, ctx.width, y, lut, ctx.hlgBuf)
        }
    }

    /** Compose CWCM(SC(LMT)) on the 64^3 lattice -> (3,64,64,64) flat [ch][b][g][r]. */
    private fun composeBasicToneLut(m: OppoMaster, p: OppoParams, w: FloatArray): FloatArray {
        val n64 = OppoMaster.LUT64
        val n64_3 = n64 * n64 * n64
        val lmt3 = FloatArray(3 * n64_3)
        // blend 6 slots by weights -> (3,64,64,64)
        for (b in 0 until n64) for (g in 0 until n64) for (r in 0 until n64) {
            for (ch in 0 until 3) {
                var acc = 0f
                for (s in 0 until 6) {
                    acc += w[s] * m.lmtSlotValue(p.look, s, ch, b, g, r)
                }
                val idx = (ch * n64 + b) * n64 * n64 + g * n64 + r
                lmt3[idx] = acc
            }
        }
        if (p.tone == 0f && p.saturation == 0f && p.warmth == 0f && p.tint == 0f) return lmt3

        // SC: blend 3x3 grid, then trilinear over all 64^3 lattice points
        var pts = FloatArray(n64_3 * 3)
        run {
            var i = 0
            for (b in 0 until n64) for (g in 0 until n64) for (r in 0 until n64) {
                val idx = (b * n64 + g) * n64 + r
                val rr = lmt3[idx]
                val gg = lmt3[n64_3 + idx]
                val bb = lmt3[2 * n64_3 + idx]
                pts[i] = rr; pts[i + 1] = gg; pts[i + 2] = bb
                i += 3
            }
        }
        if (p.tone != 0f || p.saturation != 0f) {
            val sc3 = blendGrid3x3(m.sc, p.saturation, p.tone, 16)
            pts = applyTrilinearAll(sc3, 16, pts)
        }
        if (p.warmth != 0f || p.tint != 0f) {
            val cw3 = blendGrid3x3(m.cwcm, p.warmth, p.tint, 16)
            pts = applyTrilinearAll(cw3, 16, pts)
        }
        // reshape (64^3, 3) -> (3,64,64,64) [ch][b][g][r]
        val out = FloatArray(3 * n64_3)
        var i = 0
        for (b in 0 until n64) for (g in 0 until n64) for (r in 0 until n64) {
            val idx = (b * n64 + g) * n64 + r
            out[idx] = pts[i]
            out[n64_3 + idx] = pts[i + 1]
            out[2 * n64_3 + idx] = pts[i + 2]
            i += 3
        }
        return out
    }

    /** Bilinearly blend 9 LUTs on [-100,100]^2 -> single (3,n,n,n) flat. Mirrors `_blend_grid_3x3`. */
    private fun blendGrid3x3(tables: FloatArray, axis1: Float, axis2: Float, n: Int): FloatArray {
        fun pos(v: Float): Pair<Int, Float> {
            val u = v.coerceIn(-100f, 100f) / 100f + 1f
            val i0 = if (u < 1f) 0 else 1
            return i0 to (u - i0)
        }
        val (r0, fr) = pos(axis1); val (c0, fc) = pos(axis2)
        val r1 = min(r0 + 1, 2); val c1 = min(c0 + 1, 2)
        val w00 = (1f - fr) * (1f - fc)
        val w01 = (1f - fr) * fc
        val w10 = fr * (1f - fc)
        val w11 = fr * fc
        val n3 = n * n * n
        val out = FloatArray(3 * n3)
        for (ch in 0 until 3) for (i in 0 until n3) {
            val base = ch * n3 + i
            out[base] =
                w00 * tables[OppoMaster.scIdx(r0 * 3 + c0, ch, 0, 0, 0) + i] +
                w01 * tables[OppoMaster.scIdx(r0 * 3 + c1, ch, 0, 0, 0) + i] +
                w10 * tables[OppoMaster.scIdx(r1 * 3 + c0, ch, 0, 0, 0) + i] +
                w11 * tables[OppoMaster.scIdx(r1 * 3 + c1, ch, 0, 0, 0) + i]
        }
        return out
    }

    /** Apply a (3,n,n,n) LUT to every (r,g,b) point in pts (N,3) -> new pts. */
    private fun applyTrilinearAll(lut3: FloatArray, n: Int, pts: FloatArray): FloatArray {
        val n1 = n
        val out = FloatArray(pts.size)
        var i = 0
        while (i < pts.size) {
            trilinear3(lut3, n1, pts[i], pts[i + 1], pts[i + 2], out, i)
            i += 3
        }
        return out
    }

    /** Trilinear lookup of (r,g,b) in [0,1] into (3,n,n,n) lut [ch][b][g][r], align_corners=True. */
    private fun trilinear3(lut: FloatArray, n: Int, r: Float, g: Float, b: Float, out: FloatArray, off: Int) {
        val fr = r.coerceIn(0f, 1f) * (n - 1)
        val fg = g.coerceIn(0f, 1f) * (n - 1)
        val fb = b.coerceIn(0f, 1f) * (n - 1)
        val r0 = fr.toInt().coerceIn(0, n - 1); val r1 = min(r0 + 1, n - 1); val dr = fr - r0
        val g0 = fg.toInt().coerceIn(0, n - 1); val g1 = min(g0 + 1, n - 1); val dg = fg - g0
        val b0 = fb.toInt().coerceIn(0, n - 1); val b1 = min(b0 + 1, n - 1); val db = fb - b0
        val n2 = n * n
        for (ch in 0 until 3) {
            val base = ch * n * n2
            fun v(bi: Int, gi: Int, ri: Int) = lut[base + bi * n2 + gi * n + ri]
            val c00 = v(b0, g0, r0) * (1 - dr) + v(b0, g0, r1) * dr
            val c01 = v(b0, g1, r0) * (1 - dr) + v(b0, g1, r1) * dr
            val c10 = v(b1, g0, r0) * (1 - dr) + v(b1, g0, r1) * dr
            val c11 = v(b1, g1, r0) * (1 - dr) + v(b1, g1, r1) * dr
            val c0 = c00 * (1 - dg) + c01 * dg
            val c1 = c10 * (1 - dg) + c11 * dg
            out[off + ch] = c0 * (1 - db) + c1 * db
        }
    }

    // Row application: read code row, apply lut, write hlg row.
    private fun applyLutToRow(
        code: FloatArray, width: Int, y: Int,
        lut: FloatArray, hlgOut: FloatArray,
    ) {
        for (x in 0 until width) {
            val o = (y * width + x) * 3
            trilinear3(lut, OppoMaster.LUT64, code[o], code[o + 1], code[o + 2], hlgOut, o)
        }
    }

    private fun encodeHlgRow(ctx: RenderCtx, y: Int, strength: Float, row: ShortArray) {
        val w = ctx.width
        for (x in 0 until w) {
            val o = (y * w + x) * 3
            var r = ctx.hlgBuf[o].coerceIn(0f, 1f)
            var g = ctx.hlgBuf[o + 1].coerceIn(0f, 1f)
            var b = ctx.hlgBuf[o + 2].coerceIn(0f, 1f)
            if (strength < 1f) {
                val n = neutralHlgAt(ctx, x, y)
                r = strength * r + (1f - strength) * n[0]
                g = strength * g + (1f - strength) * n[1]
                b = strength * b + (1f - strength) * n[2]
            }
            val ro = o
            row[ro] = toU16(r); row[ro + 1] = toU16(g); row[ro + 2] = toU16(b)
        }
    }

    private fun applySdrRow(ctx: RenderCtx, coef: HdrCoef, y: Int, strength: Float, row: ShortArray) {
        val w = ctx.width
        val sdrRow = FloatArray(w * 3)
        applySdrRowFloat(ctx, coef, y, sdrRow)
        for (x in 0 until w) {
            val o = x * 3
            var r = sdrRow[o].coerceIn(0f, 1f)
            var g = sdrRow[o + 1].coerceIn(0f, 1f)
            var b = sdrRow[o + 2].coerceIn(0f, 1f)
            if (strength < 1f) {
                val nr = ctx.neutralSdrAt(x, y)
                val ng = ctx.neutralSdrAt(x, y, 1)
                val nb = ctx.neutralSdrAt(x, y, 2)
                r = strength * r + (1f - strength) * nr
                g = strength * g + (1f - strength) * ng
                b = strength * b + (1f - strength) * nb
            }
            row[o] = toU16(r); row[o + 1] = toU16(g); row[o + 2] = toU16(b)
        }
    }

    /** Compute one full-res row of SDR base (Display P3, sRGB-OETF) via local-affine coefficients. */
    private fun applySdrRowFloat(ctx: RenderCtx, coef: HdrCoef, y: Int, out: FloatArray) {
        val w = ctx.width; val h = ctx.height
        val sh = coef.sh; val sw = coef.sw
        val vBase = (y + 0.5f) * 2f / h - 1f
        for (x in 0 until w) {
            val u = (x + 0.5f) * 2f / w - 1f
            val sx = (u + 1f) / 2f * sw - 0.5f
            val sy = (vBase + 1f) / 2f * sh - 0.5f
            val ho = (y * w + x) * 3
            val o = x * 3
            for (ch in 0 until 3) {
                val aa = sampleBorder(coef.a[ch], sh, sw, sy, sx)
                val bb = sampleBorder(coef.b[ch], sh, sw, sy, sx)
                out[o + ch] = (aa * ctx.hlgBuf[ho + ch] + bb).coerceIn(0f, 1f)
            }
        }
        // convert to sRGB output space (task: linear Display P3 -> sRGB then sRGB OETF)
        for (x in 0 until w) {
            val o = x * 3
            val pr = srgbEotf(out[o]); val pg = srgbEotf(out[o + 1]); val pb = srgbEotf(out[o + 2])
            val (sr, sg, sb) = mulMat3(P3_TO_SRGB, pr, pg, pb)
            out[o] = srgbOetf(sr.coerceIn(0f, 1f))
            out[o + 1] = srgbOetf(sg.coerceIn(0f, 1f))
            out[o + 2] = srgbOetf(sb.coerceIn(0f, 1f))
        }
    }

    // ------------------------------------------------------- HDRTransform CPU port
    private fun runHdrTransform(m: OppoMaster, ctx: RenderCtx): HdrCoef {
        val h = ctx.height; val w = ctx.width
        // small working image, max dim 512 (task: 512 working image, CPU)
        val sh: Int; val sw: Int
        if (min(h, w).toFloat() / max(h, w) <= 0.8f) {
            if (h > w) { sh = 512; sw = 384 } else { sh = 384; sw = 512 }
        } else {
            val sf = 512f / max(h, w)
            sh = max(16, (sf * h).toInt()); sw = max(16, (sf * w).toInt())
        }
        // area-resize full HLG (3 ch) to small
        val small = Array(3) { FloatArray(sh * sw) }
        for (ch in 0 until 3) {
            val fullCh = FloatArray(h * w)
            for (i in 0 until h * w) fullCh[i] = ctx.hlgBuf[i * 3 + ch]
            areaResize2d(fullCh, h, w, small[ch], sh, sw)
        }
        return hdrtCoefficientsFromSmall(small, sh, sw, m.tonecurve)
    }

    private fun hdrtCoefficientsFromSmall(small: Array<FloatArray>, sh: Int, sw: Int, tonecurve: FloatArray): HdrCoef {
        // hdr = small (3 ch), linear = hlg_eotf
        val lin = Array(3) { FloatArray(sh * sw) }
        for (ch in 0 until 3) for (i in 0 until sh * sw) lin[ch][i] = hlgEotf(small[ch][i])
        val n = sh * sw
        // covert = bt601_y(srgb_oetf(linear))  (1ch)
        val covert = FloatArray(n)
        val tone = FloatArray(n)
        val ootfGray = FloatArray(n)
        val dark = Array(3) { FloatArray(n) }
        for (i in 0 until n) {
            val o0 = srgbOetf(lin[0][i]); val o1 = srgbOetf(lin[1][i]); val o2 = srgbOetf(lin[2][i])
            covert[i] = 0.299f * o0 + 0.587f * o1 + 0.114f * o2
            // tone from tonecurve indexed by floor(hdr*1023+0.5)
            val t0 = tonecurveAt(tonecurve, small[0][i])
            val t1 = tonecurveAt(tonecurve, small[1][i])
            val t2 = tonecurveAt(tonecurve, small[2][i])
            tone[i] = 0.299f * t0 + 0.587f * t1 + 0.114f * t2
            ootfGray[i] = 0.2627f * lin[0][i] + 0.6780f * lin[1][i] + 0.0593f * lin[2][i]
            val og = ootfGray[i].coerceAtLeast(0f).pow(0.2f)
            for (ch in 0 until 3) {
                val v = (lin[ch][i] * og).coerceIn(0f, 1f)
                dark[ch][i] = srgbOetf(v)
            }
        }
        // color = dark / (bt601_y(dark).clamp(0,1) + 2^-23)
        val color = Array(3) { FloatArray(n) }
        for (i in 0 until n) {
            val dy = (0.299f * dark[0][i] + 0.587f * dark[1][i] + 0.114f * dark[2][i]).coerceIn(0f, 1f) + 2f.pow(-23f)
            for (ch in 0 until 3) color[ch][i] = dark[ch][i] / dy
        }
        val cg1 = avgPool2(guided(covert, covert, sh, sw, 7, 0.1f), sh, sw)  // size (sh2, sw2)
        val tg1 = avgPool2(guided(tone, tone, sh, sw, 7, 0.1f), sh, sw)
        val sh2 = sh / 2; val sw2 = sw / 2
        // lap = covert - resize(cg1 -> sh,sw)
        val cg1Up = bilinearResize2d(cg1, sh2, sw2, sh, sw)
        val lap = FloatArray(n); for (i in 0 until n) lap[i] = covert[i] - cg1Up[i]
        var mask = FloatArray(sh2 * sw2)
        for (i in 0 until sh2 * sw2) mask[i] = 1f - ((tg1[i] - 0.84f) * 6.25f).coerceIn(0f, 1f)
        mask = guided(mask, cg1, sh2, sw2, 11, 0.01f)
        for (i in 0 until sh2 * sw2) mask[i] = mask[i].coerceIn(0f, 1f)
        val coarse = FloatArray(sh2 * sw2)
        for (i in 0 until sh2 * sw2) {
            val t = tg1[i]
            coarse[i] = t.pow(1.5f) * (1f - mask[i]) + t * mask[i]
        }
        var coarseGain = FloatArray(sh2 * sw2)
        for (i in 0 until sh2 * sw2) coarseGain[i] = (coarse[i] / (cg1[i] + 2f.pow(-23f))).coerceIn(0.99f, 3f)
        coarseGain = guided(coarseGain, cg1, sh2, sw2, 11, 1e-4f)
        for (i in 0 until sh2 * sw2) coarse[i] = (cg1[i] * coarseGain[i].coerceIn(0.99f, 3f)).coerceIn(0f, 1f)
        val detailScaleSrc = FloatArray(sh2 * sw2)
        for (i in 0 until sh2 * sw2) detailScaleSrc[i] = 1f + 2f * (coarseGain[i].coerceIn(0.99f, 3f) - 1f)
        val detailScale = bilinearResize2d(detailScaleSrc, sh2, sw2, sh, sw)
        val coarseUp = bilinearResize2d(coarse, sh2, sw2, sh, sw)
        val rebuilt = FloatArray(n)
        for (i in 0 until n) rebuilt[i] = coarseUp[i] + lap[i] * detailScale[i]
        var gain = FloatArray(n)
        for (i in 0 until n) gain[i] = (rebuilt[i] / (covert[i] + 2f.pow(-23f))).coerceIn(0.99f, 3f)
        gain = guided(gain, covert, sh, sw, 11, 1e-4f)
        val luma = FloatArray(n)
        for (i in 0 until n) luma[i] = (covert[i] * gain[i].coerceIn(0.99f, 3f)).coerceIn(0f, 1f)
        // target = luma * color (broadcast)  (3ch)
        val target = Array(3) { FloatArray(n) }
        for (ch in 0 until 3) for (i in 0 until n) target[ch][i] = (luma[i] * color[ch][i]).coerceIn(0f, 1f)
        // coefficients(target, hdr=small, 3, 1e-7, reflect101=True) per channel
        val a = Array(3) { FloatArray(n) }
        val b = Array(3) { FloatArray(n) }
        for (ch in 0 until 3) {
            coefficients1ch(target[ch], small[ch], sh, sw, 3, 1e-7f, reflect101 = true, a[ch], b[ch])
        }
        return HdrCoef(a, b, sh, sw)
    }

    private fun guided(src: FloatArray, guide: FloatArray, h: Int, w: Int, size: Int, eps: Float): FloatArray {
        val a = FloatArray(h * w); val b = FloatArray(h * w)
        coefficients1ch(src, guide, h, w, size, eps, reflect101 = false, a, b)
        val ba = boxFilter2d(a, h, w, size)
        val bb = boxFilter2d(b, h, w, size)
        val out = FloatArray(h * w)
        for (i in 0 until h * w) out[i] = ba[i] * guide[i] + bb[i]
        return out
    }

    private fun coefficients1ch(
        src: FloatArray, guide: FloatArray, h: Int, w: Int, size: Int, eps: Float,
        reflect101: Boolean, a: FloatArray, b: FloatArray,
    ) {
        val mi = boxFilter2d(guide, h, w, size, reflect101)
        val mp = boxFilter2d(src, h, w, size, reflect101)
        val gg = FloatArray(h * w) { guide[it] * guide[it] }
        val gs = FloatArray(h * w) { guide[it] * src[it] }
        val vg = boxFilter2d(gg, h, w, size, reflect101)
        val cov = boxFilter2d(gs, h, w, size, reflect101)
        for (i in 0 until h * w) {
            val varI = vg[i] - mi[i] * mi[i]
            val covI = cov[i] - mi[i] * mp[i]
            a[i] = covI / (varI + eps)
            b[i] = mp[i] - a[i] * mi[i]
        }
    }
}

// ============================================================ helpers / constants
private const val X9U_BASELINE_EV = 2.0
private const val LN5 = 1.6094379124341003
private const val HLG_A = 0.17883277f
private const val HLG_B = 0.28466892f
private const val HLG_C = 0.55991073f

// SRGB_TO_XYZ (row-major), D65
private val SRGB_TO_XYZ = floatArrayOf(
    0.4124564f, 0.3575761f, 0.1804375f,
    0.2126729f, 0.7151522f, 0.0721750f,
    0.0193339f, 0.1191920f, 0.9503041f,
)
// XYZ_D65 -> linear sRGB
private val XYZ_D65_TO_SRGB = floatArrayOf(
    3.2406f, -1.5372f, -0.4986f,
    -0.9689f, 1.8758f, 0.0415f,
    0.0557f, -0.2040f, 1.0570f,
)
// Display P3 -> linear sRGB (D65)
private val P3_TO_SRGB = floatArrayOf(
    1.224745272626f, -0.2249043923085f, 0f,
    -0.04205796763421f, 1.042080949581f, 0f,
    -0.01964226961470f, -0.07865485744194f, 1.098537198779f,
)
private val IDENTITY3 = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
private val XYZ_D65 = floatArrayOf(0.95047f, 1f, 1.08883f)
private val XYZ_D50 = floatArrayOf(0.9642f, 1f, 0.8249f)
private val BRADFORD = floatArrayOf(
    0.8951f, 0.2664f, -0.1614f,
    -0.7502f, 1.7135f, 0.0367f,
    0.0389f, -0.0685f, 1.0296f,
)

// sRGB (D65) -> X9U camera raw, at the two X9U DCP illuminants (2856K, 6504K).
// Computed from the X9U Adobe Standard DCP ForwardMatrix (Bradford D65 adapted);
// mixed linearly by the standard DCP illuminant weight at runtime.
private val SRGB_TO_X9U_2856 = floatArrayOf(
    0.7684357235f, -0.12839255f, 0.0662987937f,
    0.0778550743f, 0.8955145501f, 0.0266848117f,
    -0.0234182306f, 0.0513912081f, 0.3415056538f,
)
private val SRGB_TO_X9U_6504 = floatArrayOf(
    0.4953386793f, -0.052055247f, -0.022489296f,
    0.0147851163f, 0.9516901588f, 0.0336798691f,
    -0.0683018017f, 0.0902183413f, 0.6369531925f,
)
private const val X9U_T1 = 2856f
private const val X9U_T2 = 6504f

private fun srgbToX9uAt(cct: Float): FloatArray {
    val w = ((1f / cct - 1f / X9U_T1) / (1f / X9U_T2 - 1f / X9U_T1)).coerceIn(0f, 1f)
    val out = FloatArray(9)
    for (i in 0 until 9) out[i] = (1f - w) * SRGB_TO_X9U_2856[i] + w * SRGB_TO_X9U_6504[i]
    return out
}

private fun mulMat3(m: FloatArray, r: Float, g: Float, b: Float): Triple<Float, Float, Float> = Triple(
    m[0] * r + m[1] * g + m[2] * b,
    m[3] * r + m[4] * g + m[5] * b,
    m[6] * r + m[7] * g + m[8] * b,
)

private fun u16ToFloat3(rgb16: ShortArray, y: Int, x: Int, w: Int): FloatArray {
    val o = (y * w + x) * 3
    val s = 1f / 65535f
    return floatArrayOf(
        (rgb16[o].toInt() and 0xFFFF) * s,
        (rgb16[o + 1].toInt() and 0xFFFF) * s,
        (rgb16[o + 2].toInt() and 0xFFFF) * s,
    )
}

private fun toU16(v: Float): Short = (v.coerceIn(0f, 1f) * 65535f + 0.5f).toInt().toShort()

private fun rgbToInt(r: Float, g: Float, b: Float): Int {
    val ri = (r.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
    val gi = (g.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
    val bi = (b.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
    return (255 shl 24) or (ri shl 16) or (gi shl 8) or bi
}

private fun hlgEotf(v: Float): Float =
    if (v <= 0.5f) v * v * (1f / 3f) else (exp((v - HLG_C) / HLG_A) + HLG_B) / 12f

private fun hlgOetf(v: Float): Float {
    val e = v.coerceAtLeast(0f)
    return if (e <= 1f / 12f) Math.sqrt(3.0 * e).toFloat() else HLG_A * ln(12f * e - HLG_B) + HLG_C
}

private fun srgbOetf(v: Float): Float {
    val e = v.coerceAtLeast(0f)
    return if (e < 0.0030412825601275209f) e * 12.92f else e.pow(1f / 2.4f) * 1.0550107189475866f - 0.0550107189475866f
}

private fun srgbEotf(e: Float): Float =
    if (e <= 0.04045f) e / 12.92f else ((e + 0.0550107189475866f) / 1.0550107189475866f).pow(2.4f)

private fun tonecurveAt(tc: FloatArray, code: Float): Float {
    val i = (code * 1023f + 0.5f).toInt().coerceIn(0, 1023)
    return tc[i]
}

/** np.interp(code, builtin_values, linspace(0,1,65536)): invert builtin gamma. */
private fun interpCodeToLin(code: Float, builtin: FloatArray): Double {
    // builtin is monotonic increasing [0..cap]; find index where code falls.
    if (code <= builtin[0]) return 0.0
    val last = builtin.size - 1
    if (code >= builtin[last]) return 1.0
    // binary search
    var lo = 0; var hi = last
    while (lo < hi - 1) {
        val mid = (lo + hi) ushr 1
        if (builtin[mid] <= code) lo = mid else hi = mid
    }
    val f = (code - builtin[lo]) / (builtin[hi] - builtin[lo])
    return (lo + f) / last.toDouble()
}

private fun percentile(sorted: FloatArray, p: Float): Float {
    if (sorted.isEmpty()) return 0f
    val rank = p / 100f * (sorted.size - 1)
    val lo = rank.toInt()
    val hi = min(lo + 1, sorted.size - 1)
    val f = rank - lo
    return sorted[lo] * (1 - f) + sorted[hi] * f
}

/** McCamy CCT from linear sRGB white (via SRGB_TO_XYZ -> xy). Accurate ~1-2% for 2856-6504K. */
private fun mccamyCct(srgbToXyz: FloatArray, r: Float, g: Float, b: Float): Float {
    val (xr, yg, zb) = mulMat3(srgbToXyz, r, g, b)
    val s = xr + yg + zb
    if (s <= 0f) return 6504f
    val x = xr / s; val y = yg / s
    val n = (x - 0.3320f) / (y - 0.1858f)
    return -449f * n * n * n + 3525f * n * n - 6823.3f * n + 5520.33f
}

/** White in linear sRGB (D65) for a given CCT, via Kim et al. cubic + Bradford to D65. */
private fun whiteSrgbFromCct(cct: Float): FloatArray {
    val T = cct.toDouble()
    val u = (0.860117757 + 1.54118254e-4 * T + 1.28641212e-7 * T * T) / (1 + 8.42420235e-4 * T + 7.08145163e-7 * T * T)
    val v = (0.317398726 + 4.22806245e-5 * T + 4.20481691e-8 * T * T) / (1 - 2.89741816e-5 * T + 1.61456053e-7 * T * T)
    val denom = 2 * u - 8 * v + 4
    val x = 3 * u / denom
    val y = 2 * v / denom
    val whiteXyz = floatArrayOf((x / y).toFloat(), 1f, ((1 - x - y) / y).toFloat())
    // Bradford-adapt from this white to D65
    val adapted = catBradford(whiteXyz, whiteXyz, XYZ_D65)
    val (r, g, b) = mulMat3(XYZ_D65_TO_SRGB, adapted[0], adapted[1], adapted[2])
    return floatArrayOf(r, g, b)
}

private fun catBradford(rgb: FloatArray, srcWhite: FloatArray, dstWhite: FloatArray): FloatArray {
    val bi = invert3(BRADFORD) ?: return rgb
    val bs = mulMat3(BRADFORD, srcWhite[0], srcWhite[1], srcWhite[2])
    val bd = mulMat3(BRADFORD, dstWhite[0], dstWhite[1], dstWhite[2])
    val m = floatArrayOf(
        bd.first / bs.first, 0f, 0f,
        0f, bd.second / bs.second, 0f,
        0f, 0f, bd.third / bs.third,
    )
    val brad = matMul3(m, BRADFORD)
    val full = matMul3(bi, brad)
    val (r, g, b) = mulMat3(full, rgb[0], rgb[1], rgb[2])
    return floatArrayOf(r, g, b)
}

/** HLG P3 code -> Display P3 linear scaled by 1000/203 (reference white 0.75 -> 1.0). */
private fun hlgToHdrLinear(r: Float, g: Float, b: Float): FloatArray {
    val lr = hlgEotf(r); val lg = hlgEotf(g); val lb = hlgEotf(b)
    val y = (0.2627f * lr + 0.6780f * lg + 0.0593f * lb).coerceAtLeast(0f).pow(0.2f)
    val s = (1000f / 203f) * y
    return floatArrayOf(lr * s, lg * s, lb * s)
}

// ----------------------- 2D image ops (CPU) -----------------------
/** Reflect index for 0-based array of length [len]. */
private fun reflect(idx: Int, len: Int, mode101: Boolean): Int {
    if (idx < 0) return if (mode101) -idx else -idx - 1
    if (idx >= len) return if (mode101) 2 * len - 2 - idx else 2 * len - 1 - idx
    return idx
}

private fun boxFilter2d(src: FloatArray, h: Int, w: Int, size: Int, reflect101: Boolean = false): FloatArray {
    val dst = FloatArray(h * w)
    if (size <= 1) { System.arraycopy(src, 0, dst, 0, h * w); return dst }
    val r = size / 2
    val inv = 1f / (size * size)
    // horizontal pass into temp
    val tmp = FloatArray(h * w)
    for (y in 0 until h) {
        val row = y * w
        for (x in 0 until w) {
            var sum = 0f
            var k = 0
            while (k < size) { sum += src[row + reflect(x - r + k, w, reflect101)]; k++ }
            tmp[row + x] = sum / size
        }
    }
    // vertical pass
    val col = IntArray(w)
    for (y in 0 until h) {
        for (x in 0 until w) col[x] = reflect(y - r, h, reflect101) * w + x
        for (x in 0 until w) {
            var sum = 0f
            var k = 0
            while (k < size) {
                sum += tmp[reflect(y - r + k, h, reflect101) * w + x]
                k++
            }
            dst[y * w + x] = sum / size
        }
    }
    return dst
}

private fun avgPool2(src: FloatArray, h: Int, w: Int): FloatArray {
    val dh = h / 2; val dw = w / 2
    val out = FloatArray(dh * dw)
    for (y in 0 until dh) for (x in 0 until dw) {
        val i0 = (2 * y) * w + 2 * x
        out[y * dw + x] = (src[i0] + src[i0 + 1] + src[i0 + w] + src[i0 + w + 1]) * 0.25f
    }
    return out
}

/** Bilinear resize align_corners=False. */
private fun bilinearResize2d(src: FloatArray, sh: Int, sw: Int, dh: Int, dw: Int): FloatArray {
    val out = FloatArray(dh * dw)
    for (y in 0 until dh) {
        val fy = (y + 0.5f) * sh / dh - 0.5f
        val y0 = fy.toInt().coerceIn(0, sh - 1)
        val y1 = (y0 + 1).coerceAtMost(sh - 1)
        val dy = fy - y0
        for (x in 0 until dw) {
            val fx = (x + 0.5f) * sw / dw - 0.5f
            val x0 = fx.toInt().coerceIn(0, sw - 1)
            val x1 = (x0 + 1).coerceAtMost(sw - 1)
            val dx = fx - x0
            val v00 = src[y0 * sw + x0]; val v01 = src[y0 * sw + x1]
            val v10 = src[y1 * sw + x0]; val v11 = src[y1 * sw + x1]
            out[y * dw + x] = (v00 * (1 - dx) + v01 * dx) * (1 - dy) + (v10 * (1 - dx) + v11 * dx) * dy
        }
    }
    return out
}

/** Area (box-average) resize via 2D prefix sums. Equivalent to `_area`. */
private fun areaResize2d(src: FloatArray, h: Int, w: Int, dst: FloatArray, dh: Int, dw: Int) {
    // prefix sum (h+1)x(w+1)
    val pre = DoubleArray((h + 1) * (w + 1))
    for (y in 0 until h) {
        var rowSum = 0.0
        val preRow = (y + 1) * (w + 1)
        val srcRow = y * w
        for (x in 0 until w) {
            rowSum += src[srcRow + x]
            pre[preRow + x + 1] = pre[preRow - (w + 1) + x + 1] + rowSum
        }
    }
    for (y in 0 until dh) {
        val y0 = y * h.toDouble() / dh; val y1 = (y + 1) * h.toDouble() / dh
        val yi0 = y0.toInt(); val yi1 = min(y1.toInt(), h - 1)
        val fy0 = y0 - yi0; val fy1 = y1 - yi1
        for (x in 0 until dw) {
            val x0 = x * w.toDouble() / dw; val x1 = (x + 1) * w.toDouble() / dw
            val xi0 = x0.toInt(); val xi1 = min(x1.toInt(), w - 1)
            val fx0 = x0 - xi0; val fx1 = x1 - xi1
            val i00 = pre[yi0 * (w + 1) + xi0]
            val i01 = pre[yi0 * (w + 1) + xi1 + 1]
            val i10 = pre[(yi1 + 1) * (w + 1) + xi0]
            val i11 = pre[(yi1 + 1) * (w + 1) + xi1 + 1]
            val c00 = i00; val c10 = i01 - i00
            val c01 = i10 - i00; val c11 = i11 - i01 - i10 + i00
            val integ0 = c00 + c10 * fx0
            val integ1 = c00 + c10 * fx1
            val integ2 = c01 + c11 * fx0
            val integ3 = c01 + c11 * fx1
            val v0 = integ0 + (integ1 - integ0) * 1f // at y0
            // area = F(x1,y1) - F(x0,y1) - F(x1,y0) + F(x0,y0)
            fun f(px: Double, py: Double): Double {
                val ix = px.toInt().coerceIn(0, w); val iy = py.toInt().coerceIn(0, h)
                return pre[iy * (w + 1) + ix]
            }
            val area = f(x1, y1) - f(x0, y1) - f(x1, y0) + f(x0, y0)
            dst[y * dw + x] = (area / ((x1 - x0) * (y1 - y0))).toFloat()
        }
    }
}

/** Bilinear sample with border (clamp) padding, align_corners=False coordinate mapping. */
private fun sampleBorder(img: FloatArray, h: Int, w: Int, y: Float, x: Float): Float {
    val x0 = x.toInt().coerceIn(0, w - 1)
    val y0 = y.toInt().coerceIn(0, h - 1)
    val x1 = (x0 + 1).coerceAtMost(w - 1)
    val y1 = (y0 + 1).coerceAtMost(h - 1)
    val dx = (x - x0).coerceIn(0f, 1f)
    val dy = (y - y0).coerceIn(0f, 1f)
    val v00 = img[y0 * w + x0]; val v01 = img[y0 * w + x1]
    val v10 = img[y1 * w + x0]; val v11 = img[y1 * w + x1]
    return (v00 * (1 - dx) + v01 * dx) * (1 - dy) + (v10 * (1 - dx) + v11 * dx) * dy
}

// ----------------------- neutral pass (for strength blend) -----------------------
private fun neutralLinearSrgb(ctx: RenderCtx, x: Int, y: Int, ch: Int): Float {
    val cam = u16ToFloat3(ctx.rgb16, y, x, ctx.width)
    val (sr, sg, sb) = mulMat3(ctx.neutralDisplay, cam[0], cam[1], cam[2])
    val v = when (ch) { 0 -> sr; 1 -> sg; else -> sb } * ctx.expGain
    return v.coerceAtLeast(0f)
}

private fun RenderCtx.neutralSdrAt(x: Int, y: Int, ch: Int = 0): Float {
    val v = neutralLinearSrgb(this, x, y, ch).coerceIn(0f, 1f)
    return srgbOetf(v)
}

private fun neutralHlgAt(ctx: RenderCtx, x: Int, y: Int): FloatArray {
    // neutral Display P3 HLG: linear sRGB -> linear P3 -> HLG OETF
    val sr = neutralLinearSrgb(ctx, x, y, 0).coerceIn(0f, 1f)
    val sg = neutralLinearSrgb(ctx, x, y, 1).coerceIn(0f, 1f)
    val sb = neutralLinearSrgb(ctx, x, y, 2).coerceIn(0f, 1f)
    // sRGB -> linear P3 = inverse of P3_TO_SRGB
    val (pr, pg, pb) = mulMat3(SRGB_TO_P3, sr, sg, sb)
    return floatArrayOf(hlgOetf(pr.coerceIn(0f, 1f)), hlgOetf(pg.coerceIn(0f, 1f)), hlgOetf(pb.coerceIn(0f, 1f)))
}

private val SRGB_TO_P3: FloatArray = invert3(P3_TO_SRGB)!!

private class RenderCtx(
    val width: Int,
    val height: Int,
    val code: FloatArray,
    val hlgBuf: FloatArray,
    val neutralDisplay: FloatArray,
    val expGain: Float,
    val rgb16: ShortArray,
    val lmtWeights: FloatArray,
    val cct: Float,
)

private class HdrCoef(val a: Array<FloatArray>, val b: Array<FloatArray>, val sh: Int, val sw: Int)
