package com.anycam.mobile.color

import android.content.Context
import android.graphics.Bitmap
import com.anycam.mobile.film.FilmEngine
import com.anycam.mobile.oppo.OppoEngine
import com.anycam.mobile.oppo.OppoParams
import com.anycam.mobile.x2d.X2dEngine
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Shared CPU worker pool for the per-pixel renderers. Preview, neutral and OPPO
 * renders all run through it, so the app never spawns a pool per render.
 */
internal object RenderPool {
    val workers: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
    val exec: ExecutorService by lazy {
        Executors.newFixedThreadPool(workers) { r ->
            Thread(r, "anycam-render").apply { isDaemon = true }
        }
    }
}

/**
 * Global basic adjustments layered on top of the neutral render.
 * All defaults are no-ops, so the look pipeline behaves exactly as before.
 */
data class Adjustments(
    /** Exposure in EV, typically [-2, +2]. */
    val exposure: Float = 0f,
    /** Highlight gain in [-1, 1]: >0 brightens, <0 recovers/darkens. */
    val highlights: Float = 0f,
    /** Shadow lift in [-1, 1]: >0 lifts shadows, <0 deepens. */
    val shadows: Float = 0f,
    /** White-balance shift in [-1, 1]: >0 = warmer. */
    val temperature: Float = 0f,
    /** Chroma/luma noise reduction strength 0..1 (0 = off). */
    val denoise: Float = 0f,
    /** Unsharp-mask amount 0..1 (0 = off). */
    val sharpen: Float = 0f,
    /** Vignette amount in [-1, 1]: 0 = off, >0 darkens corners, <0 brightens them. */
    val vignette: Float = 0f,
    /** OPPO Master BasicTone controls; -1 selects scene-adaptive LMT. */
    val oppoLmt: Int = -1,
    val oppoTone: Float = 0f,
    val oppoSaturation: Float = 0f,
    val oppoWarmth: Float = 0f,
    val oppoTint: Float = 0f,
    val oppoLux: Float = 200f,
    /**
     * How much of the OPPO style's own colour (0..1) is kept. 0 restores the source
     * colour (no cast); 1 is the untouched OPPO rendering.
     */
    val oppoWarmRetention: Float = 0.8f,
    /** Scene CCT (Kelvin) read from the DNG's as-shot WB; not user-editable. */
    val oppoSceneCct: Float = 5500f,
    /** DNG BaselineExposure, shared by every engine's scene-exposure mapping. */
    val sceneBaselineEv: Float = 0f,
)

/** Receives one row of interleaved RGB16 (display space) at a time. */
fun interface RowSink {
    fun onRow(y: Int, row: ShortArray)
}

/**
 * Colour engine for RAW linear RGB16 input.
 *
 * Pipeline:
 *   linear cam RGB16
 *     → [neutralDisplay]  cam_rgb → linear sRGB
 *     → exposure / WB     (global basic adjustments)
 *     → gamma encode (LUT)        → display RGB 0..1  ("neutral")
 *     → shadows / highlights      (global basic adjustments)
 *     → [look kernel + contrast]  display-space artistic transform
 *     → hue-preserving highlight compression (no per-channel clipping)
 *     → tone curves (0..255 LUT)
 *     → film grain (hash noise)
 *     → blend with neutral at `strength`
 *
 * Rendering is implemented row-by-row so 16-bit lossless export can stream
 * without allocating a full second image buffer.
 */
object ColorEngine {

    @Volatile
    private var appContext: Context? = null

    /** Supplies the assets needed by the X2D and FotuFilm engines. */
    fun initialize(context: Context) {
        appContext = context.applicationContext
    }

    private fun requireContext(): Context =
        appContext ?: throw IllegalStateException("ColorEngine.initialize() must be called first")

    /** Source matrix with user exposure/WB folded in; shared by SDR and HLG asset engines. */
    internal fun adjustedSourceMatrix(neutralDisplay: FloatArray?, adj: Adjustments): FloatArray {
        val gain = 2.0.pow((adj.exposure + adj.sceneBaselineEv).toDouble()).toFloat()
        val tR = gain * (1f + adj.temperature * 0.22f).coerceAtLeast(0.05f)
        val tB = gain * (1f - adj.temperature * 0.22f).coerceAtLeast(0.05f)
        val b = neutralDisplay ?: floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        return floatArrayOf(
            b[0] * tR, b[1] * tR, b[2] * tR,
            b[3] * gain, b[4] * gain, b[5] * gain,
            b[6] * tB, b[7] * tB, b[8] * tB,
        )
    }

    private val IDENTITY_CURVE = Curves.identity()
    private const val INV_65535 = 1f / 65535f
    private const val OPAQUE = (-0x1000000) // 0xFF000000

    private const val LUT_SIZE = 65536
    private val GAMMA_LUT = FloatArray(LUT_SIZE + 1) { i ->
        val v = i.toFloat() / LUT_SIZE
        Math.pow(v.toDouble(), 1.0 / 2.2).toFloat()
    }

    private inline fun enc(v: Float): Float {
        if (v <= 0f) return 0f
        if (v >= 1f) return 1f
        return GAMMA_LUT[(v * LUT_SIZE).toInt()]
    }

    private fun v16(v: Float): Short = (v.coerceIn(0f, 1f) * 65535f).roundToInt().toShort()

    /** sRGB transfer functions used by the OPPO output path (which is sRGB-encoded). */
    private fun srgbDecode(v: Float): Float =
        if (v <= 0.04045f) v / 12.92f
        else ((v + 0.0550107189475866f) / 1.0550107189475866f).coerceAtLeast(0f).pow(2.4f)

    private fun srgbEncode(v: Float): Float =
        if (v <= 0.0030412825601275209f) v * 12.92f
        else v.coerceAtLeast(0f).pow(1f / 2.4f) * 1.0550107189475866f - 0.0550107189475866f

    // 16-bit sRGB transfer tables: the OPPO render loop processes every pixel in
    // Kotlin on the CPU, and nine pow() calls per pixel dominated its runtime.
    // Inputs are 16-bit encoded values; outputs are 16-bit encoded too, so the
    // tables are exact for this pipeline.
    internal val srgbDecodeTable: FloatArray by lazy { FloatArray(65536) { srgbDecode(it / 65535f) } }
    internal val srgbEncodeTable: FloatArray by lazy { FloatArray(65536) { srgbEncode(it / 65535f) } }

    // Fixed tone shaping applied to every render (preview, thumbnails, export)
    // to approximate the camera JPEG: deepen blacks and add micro-contrast so the
    // image no longer looks flat/hazy after the uniform auto-exposure lift.
    // Tuned against three Xiaomi 15 Ultra DNGs.
    private const val SHAPE_LUT_SIZE = 4096
    private const val BLACK_POINT = 0.030f
    private const val SHOULDER_T = 0.78f
    private const val SHOULDER_M = 0.94f
    private val SHAPE_LUT = FloatArray(SHAPE_LUT_SIZE + 1) { i ->
        val v = i.toFloat() / SHAPE_LUT_SIZE
        var x = (v - BLACK_POINT) / (1f - BLACK_POINT)
        if (x < 0f) x = 0f
        if (x > SHOULDER_T) {
            // Highlight shoulder: compress the top end into [T, M] instead of
            // clipping to pure white, so bright skies/white subjects keep gradation
            // and the centre of high-contrast shots no longer blows out.
            val k = Math.tanh(((x - SHOULDER_T) / (1f - SHOULDER_T)).toDouble()).toFloat() /
                Math.tanh(1.0).toFloat()
            x = SHOULDER_T + (SHOULDER_M - SHOULDER_T) * k
        }
        if (x > 1f) 1f else x
    }

    private fun shape(v: Float): Float {
        if (v <= 0f) return SHAPE_LUT[0]
        if (v >= 1f) return SHAPE_LUT[SHAPE_LUT_SIZE]
        return SHAPE_LUT[(v * SHAPE_LUT_SIZE).toInt()]
    }

    /**
     * Radial corner multiplier applied in display space.
     * amount > 0 darkens corners (artistic vignette); amount < 0 brightens them
     * (counteracts uncorrected lens shading baked into the RAW).
     * Center maps to factor 1.0, image corners to factor (1 - amount).
     * Aspect-normalized so the corner value is independent of image dimensions.
     */
    private class Vignette(width: Int, height: Int, amount: Float) {
        private val a = amount.coerceIn(-1f, 1f)
        private val hw = ((width - 1) * 0.5f).takeIf { it > 0f } ?: 1f
        private val hh = ((height - 1) * 0.5f).takeIf { it > 0f } ?: 1f
        private var lastY = -1
        private var ny2 = 0f

        fun factor(x: Int, y: Int): Float {
            if (y != lastY) {
                val ny = (y - hh) / hh
                ny2 = ny * ny
                lastY = y
            }
            val nx = (x - hw) / hw
            val t = (nx * nx + ny2) * 0.5f
            return (1f - a * t).coerceIn(0f, 1.5f)
        }
    }

    /** Shadow/highlight tone shaping in display space (0..1). */
    private inline fun tone(v0: Float, shadows: Float, highlights: Float): Float {
        var t = v0
        if (shadows != 0f) {
            val d = 1f - t
            t += shadows * d * d * 0.45f
        }
        if (highlights != 0f) {
            t += highlights * t * t * 0.45f
        }
        return if (t < 0f) 0f else if (t > 1f) 1f else t
    }

    // ---------------- Spatial post-processing (denoise / sharpen) ----------------

    /**
     * Streaming 3x3 spatial filter applied to the final display-space rows.
     * Denoise blends toward a Gaussian blur; sharpen is an unsharp mask using the
     * same blur. Rows are buffered two-deep so only three rows are ever alive.
     */
    private class SpatialFilter(
        private val width: Int,
        private val denoise: Float,
        private val sharpen: Float,
        private val down: RowSink,
    ) : RowSink {

        private var older: ShortArray? = null
        private var newer: ShortArray? = null
        private var outY = 0
        private val out = ShortArray(width * 3)

        override fun onRow(y: Int, row: ShortArray) {
            val copy = row.copyOf()
            val mid = newer
            if (mid == null) {
                newer = copy
                return
            }
            emit(older ?: mid, mid, copy, outY++)
            older = mid
            newer = copy
        }

        fun finish() {
            val mid = newer ?: return
            emit(older ?: mid, mid, mid, outY++)
        }

        private fun emit(top: ShortArray, mid: ShortArray, bot: ShortArray, y: Int) {
            val w = width
            val d = denoise
            val s = sharpen * 1.4f
            val rows = arrayOf(top, mid, bot)
            val pr = FloatArray(9)
            val pg = FloatArray(9)
            val pb = FloatArray(9)
            val yl = FloatArray(9)
            for (x in 0 until w) {
                val xm = if (x > 0) x - 1 else 0
                val xp = if (x < w - 1) x + 1 else w - 1
                val x0 = xm * 3
                val x1 = x * 3
                val x2 = xp * 3
                var k = 0
                for (ry in 0 until 3) {
                    val row = rows[ry]
                    for (rx in 0 until 3) {
                        val o = when (rx) { 0 -> x0; 1 -> x1; else -> x2 }
                        val rv = (row[o].toInt() and 0xFFFF) * INV_65535
                        val gv = (row[o + 1].toInt() and 0xFFFF) * INV_65535
                        val bv = (row[o + 2].toInt() and 0xFFFF) * INV_65535
                        pr[k] = rv; pg[k] = gv; pb[k] = bv
                        yl[k] = 0.2126f * rv + 0.7152f * gv + 0.0722f * bv
                        k++
                    }
                }
                val yc = yl[4]
                val cb0 = (pb[4] - yc) / 1.8556f
                val cr0 = (pr[4] - yc) / 1.5748f
                // Edge-aware (bilateral) chroma smoothing: removes colour speckle and
                // demosaic false colour without touching luminance detail.
                var cbSum = 0f
                var crSum = 0f
                var wSum = 0f
                var grad = 0f
                for (i in 0 until 9) {
                    val dy = yl[i] - yc
                    val ad = if (dy < 0f) -dy else dy
                    if (ad > grad) grad = ad
                    val wgt = 1f / (1f + (dy * dy) / 0.002025f) // sL = 0.045 in 0..1
                    cbSum += ((pb[i] - yl[i]) / 1.8556f) * wgt
                    crSum += ((pr[i] - yl[i]) / 1.5748f) * wgt
                    wSum += wgt
                }
                var cb = cb0 + (cbSum / wSum - cb0) * 0.8f
                var cr = cr0 + (crSum / wSum - cr0) * 0.8f
                // Defringe: suppress magenta/green hue on strong luminance edges
                // (purple fringing / false colour at high-contrast boundaries).
                if (grad > 0.06f && cb * cr > 0f) {
                    val edge = ((grad - 0.06f) / 0.10f).coerceAtMost(1f) *
                        ((cb * cb + cr * cr) / 0.01f).coerceAtMost(1f)
                    val kill = edge * 0.8f
                    cb *= (1f - kill)
                    cr *= (1f - kill)
                }
                // Baseline chroma boost, applied AFTER denoise/defringe so it cannot
                // re-amplify the colour noise those stages just removed.
                cb *= BASE_SATURATION
                cr *= BASE_SATURATION
                // Luma denoise + unsharp mask. Sharpening luminance only avoids the
                // colour halos a per-channel USM would create.
                val gauss = (yl[0] + 2f * yl[1] + yl[2] + 2f * yl[3] + 4f * yl[4] +
                    2f * yl[5] + yl[6] + 2f * yl[7] + yl[8]) / 16f
                var yy = yc + (gauss - yc) * d
                if (s > 0f) yy += (yy - gauss) * s
                val rr = yy + 1.5748f * cr
                val bb = yy + 1.8556f * cb
                val gg = (yy - 0.2126f * rr - 0.0722f * bb) / 0.7152f
                out[x1] = (rr * 65535f).roundToInt().coerceIn(0, 65535).toShort()
                out[x1 + 1] = (gg * 65535f).roundToInt().coerceIn(0, 65535).toShort()
                out[x1 + 2] = (bb * 65535f).roundToInt().coerceIn(0, 65535).toShort()
            }
            down.onRow(y, out)
        }
    }

    // Baseline unsharp amount that mimics in-camera sharpening; the user's
    // sharpen slider layers on top of it.
    private const val BASE_SHARPEN = 0.48f

    // Mild chroma boost so saturated colours (notably reds) keep the density of the
    // in-camera JPEG. Applied in SpatialFilter *after* chroma denoise/defringe so it
    // cannot re-amplify the colour noise those stages remove.
    private const val BASE_SATURATION = 1.08f

    private fun spatialFilterOrNull(width: Int, adj: Adjustments, sink: RowSink): SpatialFilter =
        SpatialFilter(
            width,
            adj.denoise.coerceIn(0f, 1f),
            (BASE_SHARPEN + adj.sharpen.coerceIn(0f, 1f) * 0.7f).coerceIn(0f, 1f),
            sink,
        )

    // ---------------- Neutral ----------------

    /** Streams the neutral ("original") image as RGB16 display-space rows. */
    fun renderNeutralRows16(
        rgb16: ShortArray,
        width: Int,
        height: Int,
        neutralDisplay: FloatArray?,
        adj: Adjustments,
        sink: RowSink,
    ) {
        val filter = spatialFilterOrNull(width, adj, sink)
        val target: RowSink = filter
        val vig = if (adj.vignette != 0f) Vignette(width, height, adj.vignette) else null

        val m = neutralDisplay ?: IDENTITY3
        val m0 = m[0]; val m1 = m[1]; val m2 = m[2]
        val m3 = m[3]; val m4 = m[4]; val m5 = m[5]
        val m6 = m[6]; val m7 = m[7]; val m8 = m[8]

        val gain = 2.0.pow((adj.exposure + adj.sceneBaselineEv).toDouble()).toFloat()
        val tR = gain * (1f + adj.temperature * 0.22f).coerceAtLeast(0.05f)
        val tB = gain * (1f - adj.temperature * 0.22f).coerceAtLeast(0.05f)
        val sh = adj.shadows
        val hi = adj.highlights

        val row = ShortArray(width * 3)
        fun renderSpan(y: Int, x0: Int, x1: Int) {
            var i = (y * width + x0) * 3
            var j = x0 * 3
            var x = x0
            while (x < x1) {
                val r = (rgb16[i].toInt() and 0xFFFF) * INV_65535
                val g = (rgb16[i + 1].toInt() and 0xFFFF) * INV_65535
                val b = (rgb16[i + 2].toInt() and 0xFFFF) * INV_65535
                i += 3

                var lr = m0 * r + m1 * g + m2 * b
                var lg = m3 * r + m4 * g + m5 * b
                var lb = m6 * r + m7 * g + m8 * b

                lr *= tR; lg *= gain; lb *= tB

                // Hue-preserving highlight compression (avoids per-channel hue shift).
                val mx = max(lr, max(lg, lb))
                if (mx > 1f) {
                    val inv = 1f / mx
                    lr *= inv; lg *= inv; lb *= inv
                }

                val nr = shape(tone(enc(lr), sh, hi))
                val ng = shape(tone(enc(lg), sh, hi))
                val nb = shape(tone(enc(lb), sh, hi))

                val vf = vig?.factor(x, y) ?: 1f
                row[j] = v16(nr * vf)
                row[j + 1] = v16(ng * vf)
                row[j + 2] = v16(nb * vf)
                j += 3
                x++
            }
        }

        // Neutral rendering uses the same row-parallel scheme as OPPO; sink order is
        // preserved so stateful filters downstream behave identically.
        val workers = if (width.toLong() * height >= 250_000L) RenderPool.workers else 1
        if (workers == 1) {
            for (y in 0 until height) {
                renderSpan(y, 0, width)
                target.onRow(y, row)
            }
        } else {
            val futures = arrayOfNulls<Future<*>>(workers)
            for (y in 0 until height) {
                for (wi in 0 until workers) {
                    val x0 = width * wi / workers
                    val x1 = width * (wi + 1) / workers
                    futures[wi] = RenderPool.exec.submit(Callable { renderSpan(y, x0, x1) })
                }
                for (f in futures) f!!.get()
                target.onRow(y, row)
            }
        }
        filter.finish()
    }

    /** Renders the neutral ("original") image — no stylization. */
    fun renderNeutral(
        rgb16: ShortArray,
        width: Int,
        height: Int,
        neutralDisplay: FloatArray?,
        adj: Adjustments = Adjustments(),
    ): Bitmap {
        val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        // One reusable row buffer instead of a full-frame IntArray keeps peak heap
        // ~4*width*height bytes lower on 50MP exports.
        val pixels = IntArray(width)
        renderNeutralRows16(rgb16, width, height, neutralDisplay, adj) { y, row ->
            var p = 0
            var j = 0
            while (j < row.size) {
                val r = (row[j].toInt() and 0xFFFF) shr 8
                val g = (row[j + 1].toInt() and 0xFFFF) shr 8
                val b = (row[j + 2].toInt() and 0xFFFF) shr 8
                pixels[p++] = OPAQUE or (r shl 16) or (g shl 8) or b
                j += 3
            }
            out.setPixels(pixels, 0, width, 0, y, width, 1)
        }
        return out
    }

    // ---------------- Styled ----------------

    /** OPPO Master output with the shared spatial and finishing adjustments. */
    private fun renderOppoRows16(
        rgb16: ShortArray,
        width: Int,
        height: Int,
        neutralDisplay: FloatArray?,
        preset: LookPreset,
        strength: Float,
        adj: Adjustments,
        sink: RowSink,
    ) {
        val filter = spatialFilterOrNull(width, adj, sink)
        val vig = if (adj.vignette != 0f) Vignette(width, height, adj.vignette) else null
        val reshape = adj.shadows != 0f || adj.highlights != 0f || vig != null

        // OPPO contributes tone/contrast, not colour: re-apply the source (neutral)
        // chromaticity at OPPO's luminance. The LMT LUT otherwise suppresses blue in
        // midtones, which turned skin and warm subjects visibly yellow.
        val m = neutralDisplay ?: IDENTITY3
        val m0 = m[0]; val m1 = m[1]; val m2 = m[2]
        val m3 = m[3]; val m4 = m[4]; val m5 = m[5]
        val m6 = m[6]; val m7 = m[7]; val m8 = m[8]
        val gain = 2.0.pow((adj.exposure + adj.sceneBaselineEv).toDouble()).toFloat()
        val tR = gain * (1f + adj.temperature * 0.22f).coerceAtLeast(0.05f)
        val tB = gain * (1f - adj.temperature * 0.22f).coerceAtLeast(0.05f)
        val keep = adj.oppoWarmRetention.coerceIn(0f, 1f)
        val dec = srgbDecodeTable
        val enc = srgbEncodeTable

        val target = RowSink { y, row ->
            var at = y * width * 3
            var j = 0
            while (j < row.size) {
                val sr = dec[row[j].toInt() and 0xFFFF]
                val sg = dec[row[j + 1].toInt() and 0xFFFF]
                val sb = dec[row[j + 2].toInt() and 0xFFFF]
                val ys = 0.299f * sr + 0.587f * sg + 0.114f * sb
                val r = (rgb16[at].toInt() and 0xFFFF) * INV_65535
                val g = (rgb16[at + 1].toInt() and 0xFFFF) * INV_65535
                val b = (rgb16[at + 2].toInt() and 0xFFFF) * INV_65535
                val nr = (m0 * r + m1 * g + m2 * b) * tR
                val ng = (m3 * r + m4 * g + m5 * b) * gain
                val nb = (m6 * r + m7 * g + m8 * b) * tB
                val yn = 0.299f * nr + 0.587f * ng + 0.114f * nb
                // Scale the neutral chromaticity to OPPO's luminance. Avoid amplifying
                // near-black camera colour noise; fall back to a neutral grey.
                val k = if (yn > 1e-5f && ys > 0f) (ys / yn).coerceIn(0f, 4f) else 0f
                val baseR = if (k > 0f) nr * k else ys
                val baseG = if (k > 0f) ng * k else ys
                val baseB = if (k > 0f) nb * k else ys
                // Blend back toward the untouched OPPO colour as the user raises 暖调.
                val or = baseR + (sr - baseR) * keep
                val og = baseG + (sg - baseG) * keep
                val ob = baseB + (sb - baseB) * keep
                row[j] = (enc[(or.coerceIn(0f, 1f) * 65535f).toInt()] * 65535f).roundToInt().toShort()
                row[j + 1] = (enc[(og.coerceIn(0f, 1f) * 65535f).toInt()] * 65535f).roundToInt().toShort()
                row[j + 2] = (enc[(ob.coerceIn(0f, 1f) * 65535f).toInt()] * 65535f).roundToInt().toShort()
                j += 3
                at += 3
            }
            if (reshape) {
                var x = 0
                var q = 0
                while (q < row.size) {
                    val vf = vig?.factor(x, y) ?: 1f
                    row[q] = v16(tone((row[q].toInt() and 0xFFFF) * INV_65535, adj.shadows, adj.highlights) * vf)
                    row[q + 1] = v16(tone((row[q + 1].toInt() and 0xFFFF) * INV_65535, adj.shadows, adj.highlights) * vf)
                    row[q + 2] = v16(tone((row[q + 2].toInt() and 0xFFFF) * INV_65535, adj.shadows, adj.highlights) * vf)
                    q += 3
                    x++
                }
            }
            filter.onRow(y, row)
        }
        OppoEngine.renderSdrRows16(
            rgb16, width, height, neutralDisplay,
            OppoParams(
                look = preset.oppoLook!!,
                lmt = adj.oppoLmt,
                tone = adj.oppoTone,
                saturation = adj.oppoSaturation,
                warmth = adj.oppoWarmth,
                tint = adj.oppoTint,
                lux = adj.oppoLux,
                exposure = adj.exposure + adj.sceneBaselineEv,
                temperature = adj.temperature,
                strength = strength,
                cct = adj.oppoSceneCct,
            ),
            target,
        )
        filter.finish()
    }

    /**
     * Common finishing path for asset-driven engines that return full-strength sRGB16.
     * Exposure/WB are folded into the source matrix so the engine and the neutral side
     * of the strength mix see exactly the same scene exposure.
     */
    private fun renderExternalRows16(
        rgb16: ShortArray,
        width: Int,
        height: Int,
        neutralDisplay: FloatArray?,
        preset: LookPreset,
        strength: Float,
        adj: Adjustments,
        sink: RowSink,
        renderer: (FloatArray, RowSink) -> Unit,
    ) {
        val filter = spatialFilterOrNull(width, adj, sink)
        val vig = if (adj.vignette != 0f) Vignette(width, height, adj.vignette) else null
        val m = adjustedSourceMatrix(neutralDisplay, adj)
        val s = strength.coerceIn(0f, 1f)
        val sh = adj.shadows
        val hi = adj.highlights
        val grainAmp = (preset.grain * 24f).toInt()
        val grainOn = grainAmp > 0
        val grainRange = grainAmp * 2 + 1
        val out = ShortArray(width * 3)

        renderer(m, RowSink { y, styled ->
            var at = y * width * 3
            var j = 0
            var x = 0
            while (x < width) {
                var sr = (styled[j].toInt() and 0xFFFF) * INV_65535
                var sg = (styled[j + 1].toInt() and 0xFFFF) * INV_65535
                var sb = (styled[j + 2].toInt() and 0xFFFF) * INV_65535
                if (grainOn) {
                    val gn = ((hashNoise(x, y) % grainRange) - grainAmp) / 255f
                    sr = (sr + gn).coerceIn(0f, 1f)
                    sg = (sg + gn).coerceIn(0f, 1f)
                    sb = (sb + gn).coerceIn(0f, 1f)
                }

                val r = (rgb16[at].toInt() and 0xFFFF) * INV_65535
                val g = (rgb16[at + 1].toInt() and 0xFFFF) * INV_65535
                val bb = (rgb16[at + 2].toInt() and 0xFFFF) * INV_65535
                var lr = m[0] * r + m[1] * g + m[2] * bb
                var lg = m[3] * r + m[4] * g + m[5] * bb
                var lb = m[6] * r + m[7] * g + m[8] * bb
                val mx = max(lr, max(lg, lb))
                if (mx > 1f) {
                    val inv = 1f / mx
                    lr *= inv; lg *= inv; lb *= inv
                }
                val nr = shape(enc(lr))
                val ng = shape(enc(lg))
                val nb = shape(enc(lb))
                var fr = nr + (sr - nr) * s
                var fg = ng + (sg - ng) * s
                var fb = nb + (sb - nb) * s
                if (sh != 0f || hi != 0f) {
                    fr = tone(fr, sh, hi)
                    fg = tone(fg, sh, hi)
                    fb = tone(fb, sh, hi)
                }
                val vf = vig?.factor(x, y) ?: 1f
                out[j] = v16(fr * vf)
                out[j + 1] = v16(fg * vf)
                out[j + 2] = v16(fb * vf)
                at += 3
                j += 3
                x++
            }
            filter.onRow(y, out)
        })
        filter.finish()
    }

    /** Streams the styled image as RGB16 display-space rows. */
    fun renderStyledRows16(
        rgb16: ShortArray,
        width: Int,
        height: Int,
        neutralDisplay: FloatArray?,
        preset: LookPreset,
        strength: Float,
        adj: Adjustments,
        sink: RowSink,
    ) {
        val s = strength.coerceIn(0f, 1f)
        if (preset.id == "none" || s <= 0f) {
            renderNeutralRows16(rgb16, width, height, neutralDisplay, adj, sink)
            return
        }
        if (preset.oppoLook != null) {
            renderOppoRows16(rgb16, width, height, neutralDisplay, preset, s, adj, sink)
            return
        }
        val x2dLook = preset.x2dLook
        if (x2dLook != null) {
            val context = requireContext()
            X2dEngine.load(context)
            renderExternalRows16(
                rgb16, width, height, neutralDisplay, preset, s, adj, sink,
            ) { matrix, rows ->
                X2dEngine.renderSdrRows16(
                    rgb16, width, height, matrix, x2dLook, adj.oppoSceneCct, rows,
                )
            }
            return
        }
        val filmId = preset.filmId
        if (filmId != null) {
            val context = requireContext()
            FilmEngine.load(context, filmId)
            renderExternalRows16(
                rgb16, width, height, neutralDisplay, preset, s, adj, sink,
            ) { matrix, rows ->
                FilmEngine.renderSdrRows16(rgb16, width, height, matrix, filmId, rows)
            }
            return
        }

        val filter = spatialFilterOrNull(width, adj, sink)
        val target: RowSink = filter
        val vig = if (adj.vignette != 0f) Vignette(width, height, adj.vignette) else null

        val m = neutralDisplay ?: IDENTITY3
        val m0 = m[0]; val m1 = m[1]; val m2 = m[2]
        val m3 = m[3]; val m4 = m[4]; val m5 = m[5]
        val m6 = m[6]; val m7 = m[7]; val m8 = m[8]

        val k = buildLookKernel(preset)
        val k0 = k[0]; val k1 = k[1]; val k2 = k[2]
        val k3 = k[3]; val k4 = k[4]; val k5 = k[5]
        val k6 = k[6]; val k7 = k[7]; val k8 = k[8]

        val offset = 0.5f * (1f - preset.contrast) + preset.brightness

        val cr = preset.curveR ?: IDENTITY_CURVE
        val cg = preset.curveG ?: IDENTITY_CURVE
        val cb = preset.curveB ?: IDENTITY_CURVE

        val grainAmp = (preset.grain * 24f).toInt()
        val grainOn = preset.grain > 0f && grainAmp > 0
        val grainRange = grainAmp * 2 + 1

        val gain = 2.0.pow((adj.exposure + adj.sceneBaselineEv).toDouble()).toFloat()
        val tR = gain * (1f + adj.temperature * 0.22f).coerceAtLeast(0.05f)
        val tB = gain * (1f - adj.temperature * 0.22f).coerceAtLeast(0.05f)
        val sh = adj.shadows
        val hi = adj.highlights

        val row = ShortArray(width * 3)
        fun renderSpan(y: Int, x0: Int, x1: Int) {
            var i = (y * width + x0) * 3
            var j = x0 * 3
            var x = x0
            while (x < x1) {
                val r = (rgb16[i].toInt() and 0xFFFF) * INV_65535
                val g = (rgb16[i + 1].toInt() and 0xFFFF) * INV_65535
                val b = (rgb16[i + 2].toInt() and 0xFFFF) * INV_65535
                i += 3

                // cam -> linear sRGB (hue-preserving highlight compression)
                var lr = m0 * r + m1 * g + m2 * b
                var lg = m3 * r + m4 * g + m5 * b
                var lb = m6 * r + m7 * g + m8 * b
                lr *= tR; lg *= gain; lb *= tB
                val mx = max(lr, max(lg, lb))
                if (mx > 1f) {
                    val inv = 1f / mx
                    lr *= inv; lg *= inv; lb *= inv
                }

                // Adjusted neutral in display space.
                val nr = shape(tone(enc(lr), sh, hi))
                val ng = shape(tone(enc(lg), sh, hi))
                val nb = shape(tone(enc(lb), sh, hi))

                // Display-space artistic transform
                var sr = k0 * nr + k1 * ng + k2 * nb + offset
                var sg = k3 * nr + k4 * ng + k5 * nb + offset
                var sb = k6 * nr + k7 * ng + k8 * nb + offset

                // Hue-preserving compression for the styled result too.
                val smx = max(sr, max(sg, sb))
                if (smx > 1f) {
                    val inv = 1f / smx
                    sr *= inv; sg *= inv; sb *= inv
                }
                if (sr < 0f) sr = 0f
                if (sg < 0f) sg = 0f
                if (sb < 0f) sb = 0f

                var ir = cr[(sr * 255f).roundToInt().coerceIn(0, 255)]
                var ig = cg[(sg * 255f).roundToInt().coerceIn(0, 255)]
                var ib = cb[(sb * 255f).roundToInt().coerceIn(0, 255)]

                // Film grain — per-pixel hash noise (no directional/periodic structure).
                if (grainOn) {
                    val n = (hashNoise(x, y) % grainRange) - grainAmp
                    // Strength is applied once in the neutral mix below; scaling here too
                    // would make grain amplitude fall off as s^2.
                    val gn = n
                    ir = (ir + gn).coerceIn(0, 255)
                    ig = (ig + gn).coerceIn(0, 255)
                    ib = (ib + gn).coerceIn(0, 255)
                }

                val nri = nr * 255f
                val ngi = ng * 255f
                val nbi = nb * 255f
                val fr = (nri + (ir - nri) * s).roundToInt().coerceIn(0, 255)
                val fg = (ngi + (ig - ngi) * s).roundToInt().coerceIn(0, 255)
                val fb = (nbi + (ib - nbi) * s).roundToInt().coerceIn(0, 255)

                val vf = vig?.factor(x, y) ?: 1f
                row[j] = ((fr * vf).roundToInt().coerceIn(0, 255) * 257).toShort()
                row[j + 1] = ((fg * vf).roundToInt().coerceIn(0, 255) * 257).toShort()
                row[j + 2] = ((fb * vf).roundToInt().coerceIn(0, 255) * 257).toShort()
                j += 3
                x++
            }
        }

        val workers = if (width.toLong() * height >= 250_000L) RenderPool.workers else 1
        if (workers == 1) {
            for (y in 0 until height) {
                renderSpan(y, 0, width)
                target.onRow(y, row)
            }
        } else {
            val futures = arrayOfNulls<Future<*>>(workers)
            for (y in 0 until height) {
                for (wi in 0 until workers) {
                    val x0 = width * wi / workers
                    val x1 = width * (wi + 1) / workers
                    futures[wi] = RenderPool.exec.submit(Callable { renderSpan(y, x0, x1) })
                }
                for (f in futures) f!!.get()
                target.onRow(y, row)
            }
        }
        filter.finish()
    }

    /**
     * Renders the styled image, blended with the neutral render at [strength].
     */
    fun renderStyled(
        rgb16: ShortArray,
        width: Int,
        height: Int,
        neutralDisplay: FloatArray?,
        preset: LookPreset,
        strength: Float,
        adj: Adjustments = Adjustments(),
    ): Bitmap {
        val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(width)
        renderStyledRows16(rgb16, width, height, neutralDisplay, preset, strength, adj) { y, row ->
            var p = 0
            var j = 0
            while (j < row.size) {
                val r = (row[j].toInt() and 0xFFFF) shr 8
                val g = (row[j + 1].toInt() and 0xFFFF) shr 8
                val b = (row[j + 2].toInt() and 0xFFFF) shr 8
                pixels[p++] = OPAQUE or (r shl 16) or (g shl 8) or b
                j += 3
            }
            out.setPixels(pixels, 0, width, 0, y, width, 1)
        }
        return out
    }

    /**
     * Integer hash producing a well-distributed non-negative value.
     * Replaces the previous linear-congruential grain which had a 65536-pixel
     * period and produced visible horizontal banding on flat areas (e.g. sky).
     */
    private fun hashNoise(x: Int, y: Int): Int {
        var h = x * 374761393 + y * 668265263
        h = (h xor (h ushr 13)) * 1274126177
        h = h xor (h ushr 16)
        return h and 0x7FFFFFFF
    }

    /**
     * Builds the display-space look kernel:
     *   contrast @ saturation @ targetMatrix @ WB
     */
    private fun buildLookKernel(p: LookPreset): FloatArray {
        val rG = (1f + p.temperature * 0.22f).coerceAtLeast(0.1f)
        val bG = (1f - p.temperature * 0.22f).coerceAtLeast(0.1f)
        val gG = (1f + p.tint * 0.12f).coerceAtLeast(0.1f)
        val wb = floatArrayOf(rG, 0f, 0f, 0f, gG, 0f, 0f, 0f, bG)

        val target = p.matrix ?: IDENTITY3

        val sat = p.saturation
        val w = floatArrayOf(0.2126f, 0.7152f, 0.0722f)
        val satM = floatArrayOf(
            sat + (1f - sat) * w[0], (1f - sat) * w[1], (1f - sat) * w[2],
            (1f - sat) * w[0], sat + (1f - sat) * w[1], (1f - sat) * w[2],
            (1f - sat) * w[0], (1f - sat) * w[1], sat + (1f - sat) * w[2],
        )

        val c = p.contrast
        val cont = floatArrayOf(c, 0f, 0f, 0f, c, 0f, 0f, 0f, c)

        return SourceCalibrator.matMul(
            cont,
            SourceCalibrator.matMul(satM, SourceCalibrator.matMul(target, wb)),
        )
    }

    private val IDENTITY3 = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
}
