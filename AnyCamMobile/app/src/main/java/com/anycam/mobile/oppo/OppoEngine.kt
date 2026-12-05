package com.anycam.mobile.oppo

import android.content.Context
import android.graphics.Bitmap
import com.anycam.mobile.color.ColorEngine
import com.anycam.mobile.color.RowSink
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** OPPO Master Mode controls. BasicTone sliders use the asset's native -100..100 axes. */
data class OppoParams(
    val look: String = "x9u",
    /** -1 selects TriggerBIN automatically; 0..5 pins LMTLut0..5. */
    val lmt: Int = -1,
    val tone: Float = 0f,
    val saturation: Float = 0f,
    val warmth: Float = 0f,
    val tint: Float = 0f,
    val lux: Float = 200f,
    val exposure: Float = 0f,
    val temperature: Float = 0f,
    val strength: Float = 1f,
    /** Scene CCT (Kelvin) from the DNG as-shot white balance; 5500 when unknown. */
    val cct: Float = 5500f,
)

data class OppoUltraHdr(val sdr: Bitmap, val gainMap: Bitmap)

object OppoEngine {
    private const val ASSET_PATH = "oppo/oppo_master.bin"
    private const val INV_65535 = 1f / 65535f

    /** Shared workers for the per-row OPPO SDR render; daemon threads never block exit. */
    private val RENDER_POOL by lazy {
        Executors.newFixedThreadPool(
            Runtime.getRuntime().availableProcessors().coerceIn(1, 4),
        ) { r -> Thread(r, "oppo-render").apply { isDaemon = true } }
    }

    @Volatile
    private var master: OppoMaster? = null

    val isReady: Boolean
        get() = master != null

    /** Loads and atomically publishes the parsed asset; repeat calls are no-ops. */
    fun load(context: Context) {
        if (master != null) return
        synchronized(this) {
            if (master == null) {
                val bytes = context.assets.open(ASSET_PATH).use { it.readBytes() }
                master = OppoMasterDecoder.decode(bytes)
            }
        }
    }

    /**
     * Streams sRGB-encoded RGB16 rows for the existing Android Bitmap/JPEG pipeline.
     * Internally the look is Display P3 HLG; the local-affine SDR result is converted
     * from linear Display P3 to sRGB before its final sRGB OETF encoding.
     */
    fun renderSdrRows16(
        rgb16: ShortArray,
        width: Int,
        height: Int,
        neutralDisplay: FloatArray?,
        params: OppoParams,
        sink: RowSink,
    ) {
        val parsed = requireLoaded()
        validateInput(rgb16, width, height, neutralDisplay, params)
        val look = prepareLook(parsed, rgb16, width, height, neutralDisplay, params)
        val affine = buildAffineMap(buildSmallHlg(look, rgb16, width, height), parsed.tonecurve)
        val row = ShortArray(width * 3)
        // The per-pixel pipeline is pure CPU work: split each row across big cores.
        // Sink calls stay on this thread and in order, so stateful filters downstream
        // (sharpen/vignette/tone) see the same sequential stream as before.
        val workers = if (width.toLong() * height >= 250_000L) {
            Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
        } else {
            1
        }
        if (workers == 1) {
            val sdr = SdrRenderer(look, affine, width, height)
            for (y in 0 until height) {
                sdr.renderSegment(rgb16, y, 0, width, width, row)
                sink.onRow(y, row)
            }
            return
        }
        val renderers = Array(workers) { SdrRenderer(look, affine, width, height) }
        val futures = arrayOfNulls<Future<*>>(workers)
        for (y in 0 until height) {
            for (wi in 0 until workers) {
                val x0 = width * wi / workers
                val x1 = width * (wi + 1) / workers
                val renderer = renderers[wi]
                futures[wi] = RENDER_POOL.submit(Callable {
                    renderer.renderSegment(rgb16, y, x0, x1, width, row)
                })
            }
            for (f in futures) f!!.get()
            sink.onRow(y, row)
        }
    }

    /**
     * Streams Display P3 HLG RGB16 rows (cICP primaries=12, transfer=18 at the writer).
     * No sRGB conversion is performed on this path.
     */
    fun renderHlgRows16(
        rgb16: ShortArray,
        width: Int,
        height: Int,
        neutralDisplay: FloatArray?,
        params: OppoParams,
        sink: RowSink,
    ) {
        val parsed = requireLoaded()
        validateInput(rgb16, width, height, neutralDisplay, params)
        val look = prepareLook(parsed, rgb16, width, height, neutralDisplay, params)
        val row = ShortArray(width * 3)
        val hlg = FloatArray(3)
        for (y in 0 until height) {
            var at = y * width * 3
            var out = 0
            for (x in 0 until width) {
                look.hlgAt(rgb16, at, hlg)
                row[out] = to16(hlg[0])
                row[out + 1] = to16(hlg[1])
                row[out + 2] = to16(hlg[2])
                at += 3
                out += 3
            }
            sink.onRow(y, row)
        }
    }

    /**
     * Android Ultra HDR adaptation: sRGB SDR base plus a half-resolution RGB gain map.
     * Gain is encoded as clamp(ln(HDR/SDR)/ln(5)), i.e. gainMapMax=log2(5).
     */
    fun renderUltraHdr(
        rgb16: ShortArray,
        width: Int,
        height: Int,
        neutralDisplay: FloatArray?,
        params: OppoParams,
    ): OppoUltraHdr {
        val parsed = requireLoaded()
        validateInput(rgb16, width, height, neutralDisplay, params)
        val look = prepareLook(parsed, rgb16, width, height, neutralDisplay, params)
        val small = buildSmallHlg(look, rgb16, width, height)
        val sdrRenderer = SdrRenderer(look, buildAffineMap(small, parsed.tonecurve), width, height)
        val sdr = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val gainWidth = maxOf(1, width / 2)
        val gainHeight = maxOf(1, height / 2)
        val gainMap = Bitmap.createBitmap(gainWidth, gainHeight, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(width)
        val encoded = FloatArray(3)
        // Only two rows are retained. Each gain-map value uses a 2x2 linear-light average.
        val hdrRows = Array(2) { FloatArray(width * 3) }
        val sdrRows = Array(2) { FloatArray(width * 3) }
        val packedGain = IntArray(gainWidth)

        fun emitGainRow(gy: Int, first: Int, second: Int) {
            val topHdr = hdrRows[first]
            val botHdr = hdrRows[second]
            val topSdr = sdrRows[first]
            val botSdr = sdrRows[second]
            for (gx in 0 until gainWidth) {
                val x0 = gx * 2
                val x1 = minOf(x0 + 1, width - 1)
                val a0 = x0 * 3
                val a1 = x1 * 3
                var r = 0
                var g = 0
                var b = 0
                for (c in 0 until 3) {
                    val hdrAverage = 0.25f * (
                        topHdr[a0 + c] + topHdr[a1 + c] +
                            botHdr[a0 + c] + botHdr[a1 + c]
                        )
                    val sdrAverage = 0.25f * (
                        topSdr[a0 + c] + topSdr[a1 + c] +
                            botSdr[a0 + c] + botSdr[a1 + c]
                        )
                    val ratio = hdrAverage / max(sdrAverage, 1e-6f)
                    val v = (ln(max(ratio, 1e-6f)) / LN_5).toFloat().coerceIn(0f, 1f)
                    when (c) {
                        0 -> r = (v * 255f).roundToInt()
                        1 -> g = (v * 255f).roundToInt()
                        else -> b = (v * 255f).roundToInt()
                    }
                }
                packedGain[gx] = OPAQUE or (r shl 16) or (g shl 8) or b
            }
            gainMap.setPixels(packedGain, 0, gainWidth, 0, gy, gainWidth, 1)
        }

        for (y in 0 until height) {
            val buffer = y and 1
            val hdrRow = hdrRows[buffer]
            val sdrRow = sdrRows[buffer]
            var at = y * width * 3
            for (x in 0 until width) {
                sdrRenderer.renderPixel(
                    rgb16, at, x, y, encoded,
                    hdrRow, x * 3, sdrRow, x * 3,
                )
                val r = (encoded[0].coerceIn(0f, 1f) * 255f).roundToInt()
                val g = (encoded[1].coerceIn(0f, 1f) * 255f).roundToInt()
                val b = (encoded[2].coerceIn(0f, 1f) * 255f).roundToInt()
                pixels[x] = OPAQUE or (r shl 16) or (g shl 8) or b
                at += 3
            }
            sdr.setPixels(pixels, 0, width, 0, y, width, 1)
            if ((y and 1) == 1) emitGainRow(y / 2, 0, 1)
        }
        // Odd image height: the final row is never paired with a row below it, so emit
        // its gain row on its own (averaging the row with itself) instead of leaving the
        // bottom gain-map row uninitialised/black.
        if ((height and 1) == 1) {
            val buffer = (height - 1) and 1
            emitGainRow(height / 2, buffer, buffer)
        }
        return OppoUltraHdr(sdr, gainMap)
    }

    /**
     * Temporary yellow-cast diagnostic: selects the brightest 1% of camera pixels (the same
     * sampling as the white-point readout) and reports the mean colour at every OPPO stage:
     * CCM output, builtin code, LUT output and the final SDR sRGB value. Comparing the
     * per-stage ratios shows which stage introduces the cast.
     */
    fun diagnoseStages(
        rgb16: ShortArray,
        width: Int,
        height: Int,
        neutralDisplay: FloatArray?,
        params: OppoParams,
    ): String {
        val parsed = requireLoaded()
        validateInput(rgb16, width, height, neutralDisplay, params)

        // Brightest 1% by camera-RGB luma on a strided grid (matches computeDiag).
        val total = width * height
        val step = (total / 20000).coerceAtLeast(1)
        val sampleTotal = (total + step - 1) / step
        val luma = FloatArray(sampleTotal)
        val linearIndex = IntArray(sampleTotal)
        var n = 0
        var i = 0
        while (i < total) {
            val at = i * 3
            val r = (rgb16[at].toInt() and 0xFFFF) * INV_65535
            val g = (rgb16[at + 1].toInt() and 0xFFFF) * INV_65535
            val b = (rgb16[at + 2].toInt() and 0xFFFF) * INV_65535
            luma[n] = 0.299f * r + 0.587f * g + 0.114f * b
            linearIndex[n] = i
            n++
            i += step
        }
        val topN = (n / 100).coerceAtLeast(1)
        val order = (0 until n).sortedByDescending { luma[it] }

        val look = prepareLook(parsed, rgb16, width, height, neutralDisplay, params)
        val small = buildSmallHlg(look, rgb16, width, height)
        val sdr = SdrRenderer(look, buildAffineMap(small, parsed.tonecurve), width, height)

        val ccmSum = DoubleArray(3)
        val codeSum = DoubleArray(3)
        val lutSum = DoubleArray(3)
        val sdrSum = DoubleArray(3)
        val ccm = FloatArray(3)
        val code = FloatArray(3)
        val lut = FloatArray(3)
        val encoded = FloatArray(3)
        for (k in 0 until topN) {
            val index = linearIndex[order[k]]
            val at = index * 3
            // renderPixel re-runs hlgAt, so the staged values below are exactly the ones
            // that produced this pixel's final SDR output.
            sdr.renderPixel(rgb16, at, index % width, index / width, encoded, null, 0, null, 0)
            look.copyCcm(ccm)
            look.copyCode(code)
            look.copyStyled(lut)
            for (c in 0 until 3) {
                ccmSum[c] += ccm[c].toDouble()
                codeSum[c] += code[c].toDouble()
                lutSum[c] += lut[c].toDouble()
                sdrSum[c] += encoded[c].toDouble()
            }
        }

        fun mean(sum: DoubleArray): String =
            "%.3f/%.3f/%.3f".format(sum[0] / topN, sum[1] / topN, sum[2] / topN)

        return buildString {
            append("OPPO 分级 look=").append(params.look).append(" n=").append(topN)
            append("\nCCM=").append(mean(ccmSum))
            append("\ncode=").append(mean(codeSum))
            append("\nLUT=").append(mean(lutSum))
            append("\nSDR=").append(mean(sdrSum))
        }
    }

    private fun requireLoaded(): OppoMaster = master
        ?: throw IllegalStateException("OPPO look is not loaded; call OppoEngine.load(context) first")

    private fun validateInput(
        rgb16: ShortArray,
        width: Int,
        height: Int,
        neutralDisplay: FloatArray?,
        params: OppoParams,
    ) {
        require(width > 0 && height > 0) { "OPPO render dimensions must be positive" }
        val expected = width.toLong() * height.toLong() * 3L
        require(expected <= Int.MAX_VALUE && rgb16.size.toLong() == expected) {
            "RGB16 buffer size does not match dimensions"
        }
        require(neutralDisplay == null || neutralDisplay.size == 9) {
            "neutralDisplay must be a row-major 3x3 matrix"
        }
        require(neutralDisplay == null || neutralDisplay.all { it.isFinite() }) {
            "neutralDisplay must contain only finite values"
        }
        require(params.lux.isFinite() && params.exposure.isFinite() && params.temperature.isFinite())
        require(params.tone.isFinite() && params.saturation.isFinite())
        require(params.warmth.isFinite() && params.tint.isFinite() && params.strength.isFinite())
        require(params.cct.isFinite() && params.cct > 0f) { "OPPO scene CCT must be positive" }
        require(params.lmt == -1 || params.lmt in 0..5) { "OPPO lmt must be -1 (auto) or 0..5" }
    }

    private fun prepareLook(
        master: OppoMaster,
        rgb16: ShortArray,
        width: Int,
        height: Int,
        neutralDisplay: FloatArray?,
        params: OppoParams,
    ): LookRenderer {
        val slots = master.slotsFor(params.look)
        val look = LookRenderer(master, neutralDisplay, params)
        val weights = if (params.lmt == -1) {
            autoLmtWeights(master, look, rgb16, width, height)
        } else {
            FloatArray(6).also { it[params.lmt] = 1f }
        }
        look.composeLut(slots, weights)
        return look
    }

    private fun to16(value: Float): Short =
        (value.coerceIn(0f, 1f) * 65535f).roundToInt().toShort()

    private const val OPAQUE = -0x1000000
    private val LN_5 = ln(5.0)
}

private const val X9U_BASELINE_EV = 2f
private const val HLG_A = 0.17883277f
private const val HLG_B = 0.28466892f
private const val HLG_C = 0.55991073f
private const val HDR_REF_SCALE = 1000f / 203f
private const val HDR_SMALL_MAX = 512

// Dual-DCP bridge target half: linear sRGB (D65) -> X9U camera raw, at the two X9U
// Adobe Standard DCP illuminants (2856 K / 6504 K). Computed from the bundled
// x9u_wide_adobe_standard.dcp ForwardMatrix (Bradford D65 adapted); mixed linearly
// by the standard DCP illuminant weight at runtime. The parser/validator lives in
// com.anycam.mobile.dcp (DcpProfile / DualDcpBridge) and is exercised by dcp tests.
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

private class LookRenderer(
    private val master: OppoMaster,
    neutralDisplay: FloatArray?,
    params: OppoParams,
) {
    private val slotsArePrepared get() = composed != null
    private var composed: FloatArray? = null
    private val basicParams = params
    private val strength = params.strength.coerceIn(0f, 1f)
    private val cap = master.cap
    private val luxBlend = params.lux > master.luxThreshold
    private val code = FloatArray(3)
    private val styled = FloatArray(3)
    /** Last CCM output, retained only so the yellow-cast diagnostic can read it. */
    private val ccmOut = FloatArray(3)

    /** Per-thread scratch so parallel row workers can share this renderer. */
    private class Scratch {
        val code = FloatArray(3)
        val styled = FloatArray(3)
        val ccm = FloatArray(3)
    }
    private val scratch = object : ThreadLocal<Scratch>() {
        override fun initialValue() = Scratch()
    }

    // Dual-DCP bridge (upstream oppo.py): the source half is the supplied
    // camera->linear-sRGB calibration matrix [neutralDisplay] (already WB calibrated);
    // the target half is linear sRGB -> X9U camera raw, reconstructed from the bundled
    // X9U Adobe Standard DCP ForwardMatrix and applied below in [frontAt].
    private val m0: Float
    private val m1: Float
    private val m2: Float
    private val m3: Float
    private val m4: Float
    private val m5: Float
    private val m6: Float
    private val m7: Float
    private val m8: Float
    // X9U Adobe DCP target-half matrix (sRGB linear -> X9U camera raw), CCT-interpolated.
    private val s9_0: Float
    private val s9_1: Float
    private val s9_2: Float
    private val s9_3: Float
    private val s9_4: Float
    private val s9_5: Float
    private val s9_6: Float
    private val s9_7: Float
    private val s9_8: Float
    private val exposure: Float
    private val gainR: Float
    private val gainB: Float
    private val ccm: FloatArray

    init {
        val m = neutralDisplay ?: IDENTITY
        m0 = m[0]; m1 = m[1]; m2 = m[2]
        m3 = m[3]; m4 = m[4]; m5 = m[5]
        m6 = m[6]; m7 = m[7]; m8 = m[8]
        exposure = 2.0.pow((params.exposure - X9U_BASELINE_EV).toDouble()).toFloat()
        require(exposure.isFinite()) { "OPPO exposure is too large" }
        // Scene CCT comes from the DNG as-shot white balance (see SourceCalibrator.sceneCct).
        // The basic temperature control trims it in addition to its WB gain. Falls back to
        // 5500 K when the file carries no usable white-balance metadata.
        val baseCct = if (params.cct.isFinite() && params.cct > 0f) params.cct else 5500f
        val cct = (baseCct / (1f + 0.5f * params.temperature).coerceAtLeast(0.2f))
            .coerceIn(1000f, 12000f)
        ccm = master.interpolateCcm(params.lux, cct)
        // Target half: linear sRGB (D65) -> X9U camera raw at the scene CCT.
        val srgbToX9u = srgbToX9uAt(cct)
        s9_0 = srgbToX9u[0]; s9_1 = srgbToX9u[1]; s9_2 = srgbToX9u[2]
        s9_3 = srgbToX9u[3]; s9_4 = srgbToX9u[4]; s9_5 = srgbToX9u[5]
        s9_6 = srgbToX9u[6]; s9_7 = srgbToX9u[7]; s9_8 = srgbToX9u[8]
        // White-balance: map the source's actual neutral into the X9U working point.
        // The source neutral is the sRGB value the supplied [neutralDisplay] gives for
        // camera white-balance space (1,1,1) — using a literal (1,1,1) assumes the
        // source matrix is perfectly neutral, so any residual white offset in the
        // matrix (e.g. a slightly warm DNG fallback matrix) became a visible cast.
        val nx = m0 + m1 + m2
        val ny = m3 + m4 + m5
        val nz = m6 + m7 + m8
        val (wx, wy, wz) = mulMat3(srgbToX9u, nx, ny, nz)
        val dcpGainR = if (wx != 0f) wy / wx else 1f
        val dcpGainB = if (wz != 0f) wy / wz else 1f
        gainR = (dcpGainR * (1f + params.temperature * 0.22f)).coerceAtLeast(0.05f)
        gainB = (dcpGainB * (1f - params.temperature * 0.22f)).coerceAtLeast(0.05f)
    }

    fun composeLut(slots: Array<FloatArray>, weights: FloatArray) {
        check(!slotsArePrepared) { "OPPO LUT already composed" }
        var base: FloatArray? = null
        for (i in 0 until 6) {
            if (weights[i] == 1f) {
                base = slots[i]
                break
            }
        }
        if (base == null) {
            val mixed = FloatArray(OPPO_LMT_VALUES)
            for (slot in 0 until 6) {
                val w = weights[slot]
                if (w == 0f) continue
                val table = slots[slot]
                for (i in mixed.indices) mixed[i] += table[i] * w
            }
            base = mixed
        }
        composed = composeBasicTone(base, master.sc, master.cwcm, basicParams)
    }

    fun copyCode(out: FloatArray) {
        out[0] = code[0]
        out[1] = code[1]
        out[2] = code[2]
    }

    /** Last CCM output (before the builtin encoding) — diagnostics only. */
    fun copyCcm(out: FloatArray) {
        out[0] = ccmOut[0]
        out[1] = ccmOut[1]
        out[2] = ccmOut[2]
    }

    /** Last LUT output (after BasicTone, before the strength blend) — diagnostics only. */
    fun copyStyled(out: FloatArray) {
        out[0] = styled[0]
        out[1] = styled[1]
        out[2] = styled[2]
    }

    fun frontAt(rgb16: ShortArray, at: Int) {
        frontInto(rgb16, at, code, ccmOut)
    }

    private fun frontInto(rgb16: ShortArray, at: Int, codeOut: FloatArray, ccmOutArr: FloatArray) {
        val r = (rgb16[at].toInt() and 0xFFFF) * INV_65535
        val g = (rgb16[at + 1].toInt() and 0xFFFF) * INV_65535
        val b = (rgb16[at + 2].toInt() and 0xFFFF) * INV_65535
        // Source half: supplied camera -> linear sRGB (already WB calibrated).
        val nr = m0 * r + m1 * g + m2 * b
        val ng = m3 * r + m4 * g + m5 * b
        val nb = m6 * r + m7 * g + m8 * b
        val sr = nr * exposure
        val sg = ng * exposure
        val sb = nb * exposure
        // Target half (X9U Adobe DCP): linear sRGB -> X9U camera raw.
        val xr = s9_0 * sr + s9_1 * sg + s9_2 * sb
        val xg = s9_3 * sr + s9_4 * sg + s9_5 * sb
        val xb = s9_6 * sr + s9_7 * sg + s9_8 * sb
        // WB: green-referenced neutral normalisation + temperature trim.
        val wr = xr * gainR
        val wg = xg
        val wb = xb * gainB
        val lr = ccm[0] * wr + ccm[1] * wg + ccm[2] * wb
        val lg = ccm[3] * wr + ccm[4] * wg + ccm[5] * wb
        val lb = ccm[6] * wr + ccm[7] * wg + ccm[8] * wb
        ccmOutArr[0] = lr
        ccmOutArr[1] = lg
        ccmOutArr[2] = lb
        encodeMain(lr, lg, lb, codeOut)
    }

    fun hlgAt(rgb16: ShortArray, at: Int, out: FloatArray) {
        frontAt(rgb16, at)
        sampleTrilinear(composed!!, OPPO_LMT_SIZE, code[0], code[1], code[2], styled)
        // Strength blends against unstyled ProProc code, so zero truly bypasses BasicTone.
        out[0] = code[0] + (styled[0] - code[0]) * strength
        out[1] = code[1] + (styled[1] - code[1]) * strength
        out[2] = code[2] + (styled[2] - code[2]) * strength
    }

    /** Thread-safe [hlgAt] for the parallel row renderer (no shared mutable state). */
    fun hlgAtFast(rgb16: ShortArray, at: Int, out: FloatArray) {
        val s = scratch.get()
        frontInto(rgb16, at, s.code, s.ccm)
        sampleTrilinear(composed!!, OPPO_LMT_SIZE, s.code[0], s.code[1], s.code[2], s.styled)
        out[0] = s.code[0] + (s.styled[0] - s.code[0]) * strength
        out[1] = s.code[1] + (s.styled[1] - s.code[1]) * strength
        out[2] = s.code[2] + (s.styled[2] - s.code[2]) * strength
    }

    private fun encodeMain(r0: Float, g0: Float, b0: Float, out: FloatArray) {
        val r = r0.coerceIn(0f, 1f)
        val g = g0.coerceIn(0f, 1f)
        val b = b0.coerceIn(0f, 1f)
        val oriR = master.builtin[(r * 65535f).toInt().coerceIn(0, 65535)]
        val oriG = master.builtin[(g * 65535f).toInt().coerceIn(0, 65535)]
        val oriB = master.builtin[(b * 65535f).toInt().coerceIn(0, 65535)]
        if (!luxBlend) {
            out[0] = min(oriR, cap)
            out[1] = min(oriG, cap)
            out[2] = min(oriB, cap)
            return
        }
        val mn = min(r, min(g, b))
        val md = when {
            r >= g && r >= b -> max(g, b)
            g >= r && g >= b -> max(r, b)
            else -> max(r, g)
        }
        val spread = (md - mn).coerceIn(0f, 1f) + 1e-9f
        val gray = 0.299f * r + 0.587f * g + 0.114f * b
        val g1 = master.builtin[(gray * 65535f).toInt().coerceIn(0, 65535)]
        val grayPow = gray.pow(1f / 2.2f).coerceIn(1e-9f, 1f)
        val ratio = g1 / grayPow
        out[0] = luxChannel(r, oriR, spread, ratio)
        out[1] = luxChannel(g, oriG, spread, ratio)
        out[2] = luxChannel(b, oriB, spread, ratio)
    }

    private fun luxChannel(v: Float, ori: Float, spread: Float, ratio: Float): Float {
        val d = (1f - (0.01f - v).coerceIn(0f, 0.01f) * 90f).coerceIn(0f, 1f)
        val d2 = d * d * d
        val weight = spread.pow(d2)
        val grayValue = (v.pow(1f / 2.2f) * ratio).coerceIn(0f, 1f)
        return min(ori * (1f - weight) + grayValue * weight, cap)
    }

    private companion object {
        private const val INV_65535 = 1f / 65535f
        private val IDENTITY = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
    }
}

private fun composeBasicTone(
    base: FloatArray,
    scTables: Array<FloatArray>,
    cwcmTables: Array<FloatArray>,
    params: OppoParams,
): FloatArray {
    val useSc = kotlin.math.abs(params.tone) >= 1e-4f || kotlin.math.abs(params.saturation) >= 1e-4f
    val useCwcm = kotlin.math.abs(params.warmth) >= 1e-4f || kotlin.math.abs(params.tint) >= 1e-4f
    if (!useSc && !useCwcm) return base
    val sc = if (useSc) blendGrid3x3(scTables, params.saturation, params.tone) else null
    val cwcm = if (useCwcm) blendGrid3x3(cwcmTables, params.warmth, params.tint) else null
    val result = FloatArray(OPPO_LMT_VALUES)
    val plane = OPPO_LMT_SIZE * OPPO_LMT_SIZE * OPPO_LMT_SIZE
    val a = FloatArray(3)
    val b = FloatArray(3)
    for (i in 0 until plane) {
        var r = base[i]
        var g = base[plane + i]
        var bl = base[2 * plane + i]
        if (sc != null) {
            sampleTrilinear(sc, OPPO_GRID_SIZE, r, g, bl, a)
            r = a[0]; g = a[1]; bl = a[2]
        }
        if (cwcm != null) {
            sampleTrilinear(cwcm, OPPO_GRID_SIZE, r, g, bl, b)
            r = b[0]; g = b[1]; bl = b[2]
        }
        result[i] = r
        result[plane + i] = g
        result[2 * plane + i] = bl
    }
    return result
}

private fun blendGrid3x3(tables: Array<FloatArray>, axis1: Float, axis2: Float): FloatArray {
    val ur = axis1.coerceIn(-100f, 100f) / 100f + 1f
    val uc = axis2.coerceIn(-100f, 100f) / 100f + 1f
    val r0 = if (ur < 1f) 0 else 1
    val c0 = if (uc < 1f) 0 else 1
    val r1 = minOf(r0 + 1, 2)
    val c1 = minOf(c0 + 1, 2)
    val fr = ur - r0
    val fc = uc - c0
    val w00 = (1f - fr) * (1f - fc)
    val w01 = (1f - fr) * fc
    val w10 = fr * (1f - fc)
    val w11 = fr * fc
    val t00 = tables[r0 * 3 + c0]
    val t01 = tables[r0 * 3 + c1]
    val t10 = tables[r1 * 3 + c0]
    val t11 = tables[r1 * 3 + c1]
    return FloatArray(OPPO_GRID_VALUES) { i ->
        t00[i] * w00 + t01[i] * w01 + t10[i] * w10 + t11[i] * w11
    }
}

private fun autoLmtWeights(
    master: OppoMaster,
    renderer: LookRenderer,
    rgb16: ShortArray,
    width: Int,
    height: Int,
): FloatArray {
    val sampleWidth = (width + 7) / 8
    val sampleHeight = (height + 7) / 8
    val samples = FloatArray(sampleWidth * sampleHeight)
    val inverse = buildInverseBuiltin(master.builtin, 4096)
    var count = 0
    var sum = 0.0
    val code = FloatArray(3)
    for (y in 0 until height step 8) {
        for (x in 0 until width step 8) {
            renderer.frontAt(rgb16, (y * width + x) * 3)
            renderer.copyCode(code)
            val r = inverseBuiltin(inverse, master.builtin.last(), code[0])
            val g = inverseBuiltin(inverse, master.builtin.last(), code[1])
            val b = inverseBuiltin(inverse, master.builtin.last(), code[2])
            val yLin = 0.299f * r + 0.587f * g + 0.114f * b
            samples[count++] = yLin
            sum += yLin.toDouble()
        }
    }
    samples.sort()
    val qHi = percentile(samples, 0.97f)
    val qLo = percentile(samples, 0.30f)
    var brightSum = 0.0
    var darkSum = 0.0
    var brightCount = 0
    var darkCount = 0
    for (v in samples) {
        if (v >= qHi) { brightSum += v.toDouble(); brightCount++ }
        if (v <= qLo) { darkSum += v.toDouble(); darkCount++ }
    }
    val bright = if (brightCount != 0) (brightSum / brightCount).toFloat() else qHi
    val dark = if (darkCount != 0) (darkSum / darkCount).toFloat() else qLo
    val avgLuma = (sum / count).toFloat() * 255f * 4f
    val ratio = bright / max(dark, 1e-4f)
    return triggerLmtWeights(avgLuma, ratio, master.trigX, master.trigY)
}

private fun buildInverseBuiltin(builtin: FloatArray, size: Int): FloatArray {
    val maxCode = builtin.last()
    return FloatArray(size + 1) { i ->
        val code = maxCode * i / size
        var lo = 0
        var hi = builtin.lastIndex
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (builtin[mid] < code) lo = mid + 1 else hi = mid
        }
        if (lo == 0) 0f else {
            val a = builtin[lo - 1]
            val b = builtin[lo]
            val f = if (b > a) (code - a) / (b - a) else 0f
            ((lo - 1).toFloat() + f.coerceIn(0f, 1f)) / 65535f
        }
    }
}

private fun inverseBuiltin(table: FloatArray, maxCode: Float, code: Float): Float {
    val p = (code / maxCode).coerceIn(0f, 1f) * (table.size - 1)
    val i = p.toInt()
    val j = minOf(i + 1, table.lastIndex)
    return table[i] + (table[j] - table[i]) * (p - i)
}

private fun percentile(sorted: FloatArray, fraction: Float): Float {
    val p = fraction * (sorted.size - 1)
    val lo = p.toInt()
    val hi = minOf(lo + 1, sorted.lastIndex)
    return sorted[lo] + (sorted[hi] - sorted[lo]) * (p - lo)
}

private class AxisMap(source: Int, destination: Int) {
    val first = IntArray(source)
    val second = IntArray(source)
    val firstWeight = FloatArray(source)
    val secondWeight = FloatArray(source)
    val norm = FloatArray(destination)

    init {
        for (i in 0 until source) {
            val left = i.toDouble() * destination / source
            val right = (i + 1).toDouble() * destination / source
            val a = floor(left).toInt().coerceIn(0, destination - 1)
            val b = minOf(a + 1, destination - 1)
            val wa = (minOf(right, (a + 1).toDouble()) - left).coerceAtLeast(0.0).toFloat()
            val wb = (right - maxOf(left, (a + 1).toDouble())).coerceAtLeast(0.0).toFloat()
            first[i] = a
            second[i] = if (wb > 0f) b else a
            firstWeight[i] = wa
            secondWeight[i] = wb
            norm[a] += wa
            if (wb > 0f) norm[b] += wb
        }
    }
}

private class SmallHlg(val width: Int, val height: Int, val data: FloatArray)

private fun buildSmallHlg(
    renderer: LookRenderer,
    rgb16: ShortArray,
    width: Int,
    height: Int,
): SmallHlg {
    val maxDimension = max(width, height)
    var sh = height
    var sw = width
    if (maxDimension > HDR_SMALL_MAX) {
        if (min(width, height).toFloat() / maxDimension <= 0.8f) {
            if (height > width) { sh = HDR_SMALL_MAX; sw = HDR_SMALL_MAX * 3 / 4 }
            else { sh = HDR_SMALL_MAX * 3 / 4; sw = HDR_SMALL_MAX }
        } else {
            val scale = HDR_SMALL_MAX.toFloat() / maxDimension
            sh = (scale * height).toInt()
            sw = (scale * width).toInt()
        }
        sh = sh.coerceIn(1, height)
        sw = sw.coerceIn(1, width)
    }
    val small = FloatArray(3 * sh * sw)
    val plane = sh * sw
    val xm = AxisMap(width, sw)
    val ym = AxisMap(height, sh)
    val hlg = FloatArray(3)
    for (y in 0 until height) {
        for (x in 0 until width) {
            renderer.hlgAt(rgb16, (y * width + x) * 3, hlg)
            for (yy in 0 until 2) {
                val wy = if (yy == 0) ym.firstWeight[y] else ym.secondWeight[y]
                if (wy == 0f) continue
                val oy = if (yy == 0) ym.first[y] else ym.second[y]
                for (xx in 0 until 2) {
                    val wx = if (xx == 0) xm.firstWeight[x] else xm.secondWeight[x]
                    if (wx == 0f) continue
                    val ox = if (xx == 0) xm.first[x] else xm.second[x]
                    val at = oy * sw + ox
                    val w = wy * wx
                    small[at] += hlg[0] * w
                    small[plane + at] += hlg[1] * w
                    small[2 * plane + at] += hlg[2] * w
                }
            }
        }
    }
    for (y in 0 until sh) {
        for (x in 0 until sw) {
            val at = y * sw + x
            val norm = ym.norm[y] * xm.norm[x]
            small[at] /= norm
            small[plane + at] /= norm
            small[2 * plane + at] /= norm
        }
    }
    return SmallHlg(sw, sh, small)
}

private class AffineMap(val width: Int, val height: Int, val a: FloatArray, val b: FloatArray)

/**
 * CPU/Android HDRTransform adaptation. The upstream multi-scale guided decomposition is
 * replaced by a direct HLG/OOTF + tonecurve target and the same local linear regression:
 * target ~= a * HLG + b. A 512-long-edge working image bounds memory, then a/b are
 * bilinearly sampled at full resolution. This remains content-dependent local affine HDR.
 */
private fun buildAffineMap(small: SmallHlg, tonecurve: FloatArray): AffineMap {
    val w = small.width
    val h = small.height
    val plane = w * h
    val target = FloatArray(3 * plane)
    for (i in 0 until plane) {
        val hr = small.data[i].coerceIn(0f, 1f)
        val hg = small.data[plane + i].coerceIn(0f, 1f)
        val hb = small.data[2 * plane + i].coerceIn(0f, 1f)
        val lr = hlgEotf(hr)
        val lg = hlgEotf(hg)
        val lb = hlgEotf(hb)
        val y = (0.2627f * lr + 0.6780f * lg + 0.0593f * lb).coerceAtLeast(0f)
        val ootf = y.pow(0.2f)
        val dr = srgbOetf((lr * ootf).coerceIn(0f, 1f))
        val dg = srgbOetf((lg * ootf).coerceIn(0f, 1f))
        val db = srgbOetf((lb * ootf).coerceIn(0f, 1f))
        val denominator = 0.299f * dr + 0.587f * dg + 0.114f * db + EPS
        val tr = tonecurve[(hr * 1023f + 0.5f).toInt().coerceIn(0, 1023)]
        val tg = tonecurve[(hg * 1023f + 0.5f).toInt().coerceIn(0, 1023)]
        val tb = tonecurve[(hb * 1023f + 0.5f).toInt().coerceIn(0, 1023)]
        val tone = 0.299f * tr + 0.587f * tg + 0.114f * tb
        target[i] = (tone * dr / denominator).coerceIn(0f, 1f)
        target[plane + i] = (tone * dg / denominator).coerceIn(0f, 1f)
        target[2 * plane + i] = (tone * db / denominator).coerceIn(0f, 1f)
    }
    val a = FloatArray(3 * plane)
    val b = FloatArray(3 * plane)
    for (y in 0 until h) {
        for (x in 0 until w) {
            val at = y * w + x
            for (c in 0 until 3) {
                val offset = c * plane
                var mi = 0f
                var mp = 0f
                var ii = 0f
                var ip = 0f
                for (dy in -1..1) {
                    val sy = reflect101(y + dy, h)
                    for (dx in -1..1) {
                        val sx = reflect101(x + dx, w)
                        val index = offset + sy * w + sx
                        val guide = small.data[index]
                        val source = target[index]
                        mi += guide
                        mp += source
                        ii += guide * guide
                        ip += guide * source
                    }
                }
                mi /= 9f; mp /= 9f; ii /= 9f; ip /= 9f
                val coefficient = (ip - mi * mp) / (ii - mi * mi + 1e-7f)
                a[offset + at] = coefficient
                b[offset + at] = mp - coefficient * mi
            }
        }
    }
    return AffineMap(w, h, a, b)
}

private class SdrRenderer(
    private val look: LookRenderer,
    private val affine: AffineMap,
    private val fullWidth: Int,
    private val fullHeight: Int,
) {
    private val hlg = FloatArray(3)
    private val p3 = FloatArray(3)
    private val srgb = FloatArray(3)
    private val decoded = ColorEngine.srgbDecodeTable
    private val encodedLut = ColorEngine.srgbEncodeTable

    /** 16-bit sRGB EOTF (linear-light) via table — exact for 16-bit inputs. */
    private fun decode16(v: Float): Float =
        decoded[(v.coerceIn(0f, 1f) * 65535f).toInt()]

    /** 16-bit sRGB OETF via table — the output is quantised to 16 bits anyway. */
    private fun encode16(v: Float): Float =
        encodedLut[(v.coerceIn(0f, 1f) * 65535f).toInt()]

    private fun q16(v: Float): Short =
        (v.coerceIn(0f, 1f) * 65535f).roundToInt().toShort()

    /**
     * Renders the [x0, x1) segment of row [y] into [out]. Uses [LookRenderer.hlgAtFast],
     * so several segments of the same row can run concurrently on different cores.
     */
    fun renderSegment(
        rgb16: ShortArray,
        y: Int,
        x0: Int,
        x1: Int,
        width: Int,
        out: ShortArray,
    ) {
        var at = (y * width + x0) * 3
        var o = x0 * 3
        var x = x0
        while (x < x1) {
            look.hlgAtFast(rgb16, at, hlg)
            applyAffine(hlg, p3, x, y)
            p3ToSrgbLinear(decode16(p3[0]), decode16(p3[1]), decode16(p3[2]), srgb)
            out[o] = q16(encode16(srgb[0].coerceAtMost(1f)))
            out[o + 1] = q16(encode16(srgb[1].coerceAtMost(1f)))
            out[o + 2] = q16(encode16(srgb[2].coerceAtMost(1f)))
            at += 3
            o += 3
            x++
        }
    }

    fun renderPixel(
        rgb16: ShortArray,
        at: Int,
        x: Int,
        y: Int,
        encoded: FloatArray,
        hdrLinear: FloatArray?,
        hdrOffset: Int,
        sdrLinear: FloatArray?,
        sdrOffset: Int,
    ) {
        look.hlgAt(rgb16, at, hlg)
        applyAffine(hlg, p3, x, y)
        val pr = decode16(p3[0])
        val pg = decode16(p3[1])
        val pb = decode16(p3[2])
        p3ToSrgbLinear(pr, pg, pb, srgb)
        // Only the display base is clipped; gain-map denominators retain above-range linear light.
        encoded[0] = encode16(srgb[0].coerceAtMost(1f))
        encoded[1] = encode16(srgb[1].coerceAtMost(1f))
        encoded[2] = encode16(srgb[2].coerceAtMost(1f))
        if (sdrLinear != null) {
            sdrLinear[sdrOffset] = srgb[0]
            sdrLinear[sdrOffset + 1] = srgb[1]
            sdrLinear[sdrOffset + 2] = srgb[2]
        }
        if (hdrLinear != null) {
            val lr = hlgEotf(hlg[0])
            val lg = hlgEotf(hlg[1])
            val lb = hlgEotf(hlg[2])
            val yy = (0.2627f * lr + 0.6780f * lg + 0.0593f * lb).coerceAtLeast(0f)
            val scale = yy.pow(0.2f) * HDR_REF_SCALE
            val hr = lr * scale
            val hg = lg * scale
            val hb = lb * scale
            p3ToSrgbLinear(hr, hg, hb, srgb)
            hdrLinear[hdrOffset] = srgb[0]
            hdrLinear[hdrOffset + 1] = srgb[1]
            hdrLinear[hdrOffset + 2] = srgb[2]
        }
    }

    private fun applyAffine(input: FloatArray, out: FloatArray, x: Int, y: Int) {
        val w = affine.width
        val h = affine.height
        val plane = w * h
        val sx = (x + 0.5f) * w / fullWidth - 0.5f
        val sy = (y + 0.5f) * h / fullHeight - 0.5f
        val x0 = floor(sx).toInt()
        val y0 = floor(sy).toInt()
        val fx = sx - x0
        val fy = sy - y0
        val xa = x0.coerceIn(0, w - 1)
        val xb = (x0 + 1).coerceIn(0, w - 1)
        val ya = y0.coerceIn(0, h - 1)
        val yb = (y0 + 1).coerceIn(0, h - 1)
        val i00 = ya * w + xa
        val i01 = ya * w + xb
        val i10 = yb * w + xa
        val i11 = yb * w + xb
        for (c in 0 until 3) {
            val offset = c * plane
            val a0 = affine.a[offset + i00] + (affine.a[offset + i01] - affine.a[offset + i00]) * fx
            val a1 = affine.a[offset + i10] + (affine.a[offset + i11] - affine.a[offset + i10]) * fx
            val b0 = affine.b[offset + i00] + (affine.b[offset + i01] - affine.b[offset + i00]) * fx
            val b1 = affine.b[offset + i10] + (affine.b[offset + i11] - affine.b[offset + i10]) * fx
            val a = a0 + (a1 - a0) * fy
            val b = b0 + (b1 - b0) * fy
            out[c] = (a * input[c] + b).coerceIn(0f, 1f)
        }
    }
}

internal fun p3ToSrgbLinear(r: Float, g: Float, b: Float, out: FloatArray) {
    out[0] = (1.2247453f * r - 0.22490439f * g).coerceAtLeast(0f)
    out[1] = (-0.04205797f * r + 1.042081f * g).coerceAtLeast(0f)
    out[2] = (-0.01964227f * r - 0.07865486f * g + 1.0985372f * b).coerceAtLeast(0f)
}

private fun reflect101(value: Int, size: Int): Int = when {
    size == 1 -> 0
    value < 0 -> -value
    value >= size -> 2 * size - 2 - value
    else -> value
}

private fun hlgEotf(value: Float): Float = if (value <= 0.5f) {
    value * value / 3f
} else {
    (exp((value - HLG_C) / HLG_A) + HLG_B) / 12f
}.coerceAtLeast(0f)

private fun srgbOetf(value: Float): Float = if (value < 0.0030412825601275209f) {
    value * 12.92f
} else {
    value.coerceAtLeast(0f).pow(1f / 2.4f) * 1.0550107189475866f - 0.0550107189475866f
}.coerceAtLeast(0f)

private fun srgbEotf(value: Float): Float = if (value <= 0.04045f) {
    value / 12.92f
} else {
    ((value + 0.0550107189475866f) / 1.0550107189475866f).coerceAtLeast(0f).pow(2.4f)
}

private const val EPS = 0.00000011920929f
