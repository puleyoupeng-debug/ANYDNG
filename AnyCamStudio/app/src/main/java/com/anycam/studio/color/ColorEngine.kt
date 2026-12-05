package com.anycam.studio.color

import android.graphics.Bitmap
import com.anycam.studio.oppo.OppoEngine
import com.anycam.studio.oppo.OppoParams
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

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
    // ---- AnyCam Studio ISP parameters (0 = disabled; default 0 until calibrated) ----
    val studioLscAmount: Float = 0f,
    val studioRawDenoise: Float = 0f,
    val studioK1Distortion: Float = 0f,
    val studioLocalHdr: Float = 0f,
    val studioAntiMoire: Float = 0f,
)

/** Receives one row of interleaved RGB16 (display space) at a time. */
fun interface RowSink {
    fun onRow(y: Int, row: ShortArray)
}

/** Ultra HDR render output: the SDR base image and its half-resolution gain map. */
data class UltraHdrResult(val sdr: Bitmap, val gainMap: Bitmap)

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

    // Local HDR tone-mapping: compresses highlights more aggressively
    // where the neighbourhood is also bright. Operates on gamma-encoded luma.
    // strength 0 = off, 1 = full. Default 0.6 blend.
    private fun localHdr(v: Float, strength: Float): Float {
        if (strength <= 0f || v <= 0.55f) return v
        val t = ((v - 0.55f) / 0.45f).coerceIn(0f, 1f)
        val k = Math.tanh((t * 1.5).toDouble()).toFloat() / Math.tanh(1.5).toFloat()
        val compressed = 0.55f + (0.93f - strength * 0.25f) * k
        return v * (1f - strength * 0.6f) + compressed * (strength * 0.6f)
    }

    /**
     * Scene-adaptive tone lift. Normally-exposed frames have their auto-gain pushed to a
     * ~0.18 median by the decoder; frames whose gain was instead capped by a bright sky
     * (backlit / high dynamic range) stay far darker. We lift only the latter, so ordinary
     * photos keep their original contrast and do not turn grey/hazy.
     */
    private fun sceneLift(rgb16: ShortArray, width: Int, height: Int): Float {
        val total = width * height
        if (total <= 0) return 0f
        val step = maxOf(1, total / 4000)
        val cap = total / step + 1
        val samples = FloatArray(cap)
        var n = 0
        var p = 0
        while (p < total && n < cap) {
            val i = p * 3
            val r = (rgb16[i].toInt() and 0xFFFF) * INV_65535
            val g = (rgb16[i + 1].toInt() and 0xFFFF) * INV_65535
            val b = (rgb16[i + 2].toInt() and 0xFFFF) * INV_65535
            samples[n++] = 0.299f * r + 0.587f * g + 0.114f * b
            p += step
        }
        if (n == 0) return 0f
        samples.sort(0, n)
        val med = samples[n / 2]
        return ((0.10f - med) / 0.08f).coerceIn(0f, 1f)
    }

    private fun shapeLutFor(lift: Float): FloatArray {
        if (lift <= 0f) return SHAPE_LUT
        val black = 0.030f - 0.018f * lift
        val gamma = 1f - 0.24f * lift
        return FloatArray(SHAPE_LUT_SIZE + 1) { i ->
            val v = i.toFloat() / SHAPE_LUT_SIZE
            var x = (v - black) / (1f - black)
            if (x < 0f) x = 0f
            if (x > SHOULDER_T) {
                val k = Math.tanh(((x - SHOULDER_T) / (1f - SHOULDER_T)).toDouble()).toFloat() /
                    Math.tanh(1.0).toFloat()
                x = SHOULDER_T + (SHOULDER_M - SHOULDER_T) * k
            }
            x = Math.pow(x.toDouble(), gamma.toDouble()).toFloat()
            if (x > 1f) 1f else x
        }
    }

    private fun shapeIn(lut: FloatArray, v: Float): Float {
        if (v <= 0f) return lut[0]
        if (v >= 1f) return lut[SHAPE_LUT_SIZE]
        return lut[(v * SHAPE_LUT_SIZE).toInt()]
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
        private val hw = (width - 1) * 0.5f
        private val hh = (height - 1) * 0.5f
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
        private val studioAntiMoire: Float,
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
                // Anti-moiré: desaturate high-freq chroma when luma window shows
                // periodic ripple — breaks coloured aliasing from Bayer grid.
                if (studioAntiMoire > 0f) {
                    val moireDelta = yl.max() - yl.min()
                    // Lower thresholds so halfSize preview (low-freq average) can still trigger.
                    if (moireDelta > 0.15f) {
                        val midFreqRipple = Math.abs(
                            (pr[0] + pr[2] - 2f * pr[4]) + (pr[6] + pr[8] - 2f * pr[4])
                        ) / 4f + Math.abs(
                            (pb[0] + pb[2] - 2f * pb[4]) + (pb[6] + pb[8] - 2f * pb[4])
                        ) / 4f
                        if (midFreqRipple > 0.05f) {
                            val desat = ((midFreqRipple - 0.05f) * 5f * studioAntiMoire).coerceIn(0f, 1f)
                            cb *= (1f - desat)
                            cr *= (1f - desat)
                        }
                    }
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
            adj.studioAntiMoire.coerceIn(0f, 1f),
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

        val gain = 2.0.pow(adj.exposure.toDouble()).toFloat()
        val tR = gain * (1f + adj.temperature * 0.22f).coerceAtLeast(0.05f)
        val tB = gain * (1f - adj.temperature * 0.22f).coerceAtLeast(0.05f)
        val sh = adj.shadows
        val hi = adj.highlights

        val shapeLut = shapeLutFor(sceneLift(rgb16, width, height))

        val row = ShortArray(width * 3)
        var i = 0
        for (y in 0 until height) {
            var j = 0
            for (x in 0 until width) {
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

                val nr = localHdr(shapeIn(shapeLut, tone(enc(lr), sh, hi)), adj.studioLocalHdr)
                val ng = localHdr(shapeIn(shapeLut, tone(enc(lg), sh, hi)), adj.studioLocalHdr)
                val nb = localHdr(shapeIn(shapeLut, tone(enc(lb), sh, hi)), adj.studioLocalHdr)

                val vf = vig?.factor(x, y) ?: 1f
                row[j] = v16(nr * vf)
                row[j + 1] = v16(ng * vf)
                row[j + 2] = v16(nb * vf)
                j += 3
            }
            target.onRow(y, row)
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
        val pixels = IntArray(width * height)
        renderNeutralRows16(rgb16, width, height, neutralDisplay, adj) { y, row ->
            var p = y * width
            var j = 0
            while (j < row.size) {
                val r = (row[j].toInt() and 0xFFFF) shr 8
                val g = (row[j + 1].toInt() and 0xFFFF) shr 8
                val b = (row[j + 2].toInt() and 0xFFFF) shr 8
                pixels[p++] = OPAQUE or (r shl 16) or (g shl 8) or b
                j += 3
            }
        }
        out.setPixels(pixels, 0, width, 0, 0, width, height)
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
        val target = RowSink { y, row ->
            if (reshape) {
                var x = 0
                var j = 0
                while (j < row.size) {
                    val vf = vig?.factor(x, y) ?: 1f
                    row[j] = v16(tone((row[j].toInt() and 0xFFFF) * INV_65535, adj.shadows, adj.highlights) * vf)
                    row[j + 1] = v16(tone((row[j + 1].toInt() and 0xFFFF) * INV_65535, adj.shadows, adj.highlights) * vf)
                    row[j + 2] = v16(tone((row[j + 2].toInt() and 0xFFFF) * INV_65535, adj.shadows, adj.highlights) * vf)
                    j += 3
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
                exposure = adj.exposure,
                temperature = adj.temperature,
                strength = strength,
            ),
            target,
        )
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

        val gain = 2.0.pow(adj.exposure.toDouble()).toFloat()
        val tR = gain * (1f + adj.temperature * 0.22f).coerceAtLeast(0.05f)
        val tB = gain * (1f - adj.temperature * 0.22f).coerceAtLeast(0.05f)
        val sh = adj.shadows
        val hi = adj.highlights

        val shapeLut = shapeLutFor(sceneLift(rgb16, width, height))

        val row = ShortArray(width * 3)
        var i = 0
        for (y in 0 until height) {
            var j = 0
            for (x in 0 until width) {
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
                val nr = localHdr(shapeIn(shapeLut, tone(enc(lr), sh, hi)), adj.studioLocalHdr)
                val ng = localHdr(shapeIn(shapeLut, tone(enc(lg), sh, hi)), adj.studioLocalHdr)
                val nb = localHdr(shapeIn(shapeLut, tone(enc(lb), sh, hi)), adj.studioLocalHdr)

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
                    val gn = (n * s).toInt()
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
            }
            target.onRow(y, row)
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
        val pixels = IntArray(width * height)
        renderStyledRows16(rgb16, width, height, neutralDisplay, preset, strength, adj) { y, row ->
            var p = y * width
            var j = 0
            while (j < row.size) {
                val r = (row[j].toInt() and 0xFFFF) shr 8
                val g = (row[j + 1].toInt() and 0xFFFF) shr 8
                val b = (row[j + 2].toInt() and 0xFFFF) shr 8
                pixels[p++] = OPAQUE or (r shl 16) or (g shl 8) or b
                j += 3
            }
        }
        out.setPixels(pixels, 0, width, 0, 0, width, height)
        return out
    }

    // ---------------- HDR export (generic, non-OPPO) ----------------

    /**
     * Ultra HDR for the generic pipeline: the SDR base is the exact same render
     * the user sees (renderStyled), and the half-resolution RGB gain map is
     * computed from the unclipped scene linear against that SDR base, so
     * highlights tone-mapped away in SDR are recoverable on an HDR display.
     */
    fun renderUltraHdr(
        rgb16: ShortArray,
        width: Int,
        height: Int,
        neutralDisplay: FloatArray?,
        preset: LookPreset,
        strength: Float,
        adj: Adjustments = Adjustments(),
    ): UltraHdrResult {
        val sdr = renderStyled(rgb16, width, height, neutralDisplay, preset, strength, adj)
        val gainMap = renderGainMap(rgb16, width, height, neutralDisplay, adj, sdr)
        return UltraHdrResult(sdr, gainMap)
    }

    /**
     * Streams Display P3 HLG RGB16 rows (cICP primaries=12, transfer=18) for the
     * generic pipeline. Scene linear (after exposure / WB) is kept unclipped so
     * highlights above SDR white retain HDR headroom; SDR white is normalised to
     * ~75% HLG signal. The display-space artistic look is carried into HDR by
     * applying its colour matrix in linear light.
     *
     * Note: adj.studioLocalHdr is intentionally not applied here — it is an SDR
     * display-space highlight compressor and would discard the HDR headroom this
     * path is trying to preserve.
     */
    fun renderHlgRows16(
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
        val useStyle = preset.id != "none" && s > 0f
        val k = if (useStyle) buildLookKernel(preset) else IDENTITY3
        val k0 = k[0]; val k1 = k[1]; val k2 = k[2]
        val k3 = k[3]; val k4 = k[4]; val k5 = k[5]
        val k6 = k[6]; val k7 = k[7]; val k8 = k[8]

        val m = neutralDisplay ?: IDENTITY3
        val m0 = m[0]; val m1 = m[1]; val m2 = m[2]
        val m3 = m[3]; val m4 = m[4]; val m5 = m[5]
        val m6 = m[6]; val m7 = m[7]; val m8 = m[8]

        val gain = 2.0.pow(adj.exposure.toDouble()).toFloat()
        val tR = gain * (1f + adj.temperature * 0.22f).coerceAtLeast(0.05f)
        val tB = gain * (1f - adj.temperature * 0.22f).coerceAtLeast(0.05f)

        val row = ShortArray(width * 3)
        var i = 0
        for (y in 0 until height) {
            var j = 0
            for (x in 0 until width) {
                val r = (rgb16[i].toInt() and 0xFFFF) * INV_65535
                val g = (rgb16[i + 1].toInt() and 0xFFFF) * INV_65535
                val b = (rgb16[i + 2].toInt() and 0xFFFF) * INV_65535
                i += 3

                var lr = (m0 * r + m1 * g + m2 * b) * tR
                var lg = (m3 * r + m4 * g + m5 * b) * gain
                var lb = (m6 * r + m7 * g + m8 * b) * tB
                if (useStyle) {
                    val nr = lr; val ng = lg; val nb = lb
                    lr = k0 * nr + k1 * ng + k2 * nb
                    lg = k3 * nr + k4 * ng + k5 * nb
                    lb = k6 * nr + k7 * ng + k8 * nb
                }
                // linear sRGB -> linear Display P3, then HLG OETF.
                val pr = SRGB_TO_P3[0] * lr + SRGB_TO_P3[1] * lg + SRGB_TO_P3[2] * lb
                val pg = SRGB_TO_P3[3] * lr + SRGB_TO_P3[4] * lg + SRGB_TO_P3[5] * lb
                val pb = SRGB_TO_P3[6] * lr + SRGB_TO_P3[7] * lg + SRGB_TO_P3[8] * lb
                row[j] = v16(hlgOetf(pr * HLG_SDR_WHITE_SCALE))
                row[j + 1] = v16(hlgOetf(pg * HLG_SDR_WHITE_SCALE))
                row[j + 2] = v16(hlgOetf(pb * HLG_SDR_WHITE_SCALE))
                j += 3
            }
            sink.onRow(y, row)
        }
    }

    private fun renderGainMap(
        rgb16: ShortArray,
        width: Int,
        height: Int,
        neutralDisplay: FloatArray?,
        adj: Adjustments,
        sdr: Bitmap,
    ): Bitmap {
        val gainWidth = maxOf(1, width / 2)
        val gainHeight = maxOf(1, height / 2)
        val gainMap = Bitmap.createBitmap(gainWidth, gainHeight, Bitmap.Config.ARGB_8888)

        val m = neutralDisplay ?: IDENTITY3
        val m0 = m[0]; val m1 = m[1]; val m2 = m[2]
        val m3 = m[3]; val m4 = m[4]; val m5 = m[5]
        val m6 = m[6]; val m7 = m[7]; val m8 = m[8]
        val gain = 2.0.pow(adj.exposure.toDouble()).toFloat()
        val tR = gain * (1f + adj.temperature * 0.22f).coerceAtLeast(0.05f)
        val tB = gain * (1f - adj.temperature * 0.22f).coerceAtLeast(0.05f)

        val packedGain = IntArray(gainWidth)
        val sdrPixels = IntArray(width)
        // Only two rows are retained; each gain-map value uses a 2x2 linear-light average.
        val hdrRows = Array(2) { FloatArray(width * 3) }
        val sdrRows = Array(2) { FloatArray(width * 3) }

        fun emitGainRow(gy: Int, first: Int, second: Int) {
            val topHdr = hdrRows[first]; val botHdr = hdrRows[second]
            val topSdr = sdrRows[first]; val botSdr = sdrRows[second]
            for (gx in 0 until gainWidth) {
                val x0 = gx * 2
                val x1 = minOf(x0 + 1, width - 1)
                val a0 = x0 * 3; val a1 = x1 * 3
                var r = 0; var g = 0; var b = 0
                for (c in 0 until 3) {
                    val hdrAvg = 0.25f * (
                        topHdr[a0 + c] + topHdr[a1 + c] + botHdr[a0 + c] + botHdr[a1 + c]
                        )
                    val sdrAvg = 0.25f * (
                        topSdr[a0 + c] + topSdr[a1 + c] + botSdr[a0 + c] + botSdr[a1 + c]
                        )
                    val v8 = (ultraHdrGain(hdrAvg, sdrAvg) * 255f).roundToInt()
                    when (c) { 0 -> r = v8; 1 -> g = v8; else -> b = v8 }
                }
                packedGain[gx] = OPAQUE or (r shl 16) or (g shl 8) or b
            }
            gainMap.setPixels(packedGain, 0, gainWidth, 0, gy, gainWidth, 1)
        }

        for (y in 0 until height) {
            val buffer = y and 1
            val hdrRow = hdrRows[buffer]
            val sdrRow = sdrRows[buffer]
            sdr.getPixels(sdrPixels, 0, width, 0, y, width, 1)
            var at = 0
            for (x in 0 until width) {
                val r = (rgb16[at].toInt() and 0xFFFF) * INV_65535
                val g = (rgb16[at + 1].toInt() and 0xFFFF) * INV_65535
                val b = (rgb16[at + 2].toInt() and 0xFFFF) * INV_65535
                at += 3
                val o = x * 3
                hdrRow[o] = (m0 * r + m1 * g + m2 * b) * tR
                hdrRow[o + 1] = (m3 * r + m4 * g + m5 * b) * gain
                hdrRow[o + 2] = (m6 * r + m7 * g + m8 * b) * tB
                val px = sdrPixels[x]
                sdrRow[o] = srgbEotf(((px shr 16) and 0xFF) / 255f)
                sdrRow[o + 1] = srgbEotf(((px shr 8) and 0xFF) / 255f)
                sdrRow[o + 2] = srgbEotf((px and 0xFF) / 255f)
            }
            if ((y and 1) == 1) emitGainRow(y / 2, 0, 1)
        }
        if (height == 1) emitGainRow(0, 0, 0)
        return gainMap
    }

    /**
     * Ultra HDR gain-map value: log5(hdrLin / sdrLin), clamped to [0, 1].
     * Mirrors OppoEngine.renderUltraHdr so the shared encoder's gainMapMax=log2(5)
     * is interpreted identically across OPPO and generic renders.
     */
    internal fun ultraHdrGain(hdrLin: Float, sdrLin: Float): Float {
        val ratio = hdrLin / max(sdrLin, 1e-6f)
        return (ln(max(ratio, 1e-6f)) / LN_5).toFloat().coerceIn(0f, 1f)
    }

    private fun srgbEotf(v: Float): Float = if (v <= 0.04045f) {
        v / 12.92f
    } else {
        ((v + 0.0550107189475866f) / 1.0550107189475866f).pow(2.4f).coerceAtLeast(0f)
    }

    private fun hlgOetf(l: Float): Float {
        val lc = l.coerceIn(0f, 1f)
        return if (lc <= 1f / 12f) {
            sqrt(3f * lc)
        } else {
            (HLG_A * ln((12f * lc - HLG_B).toDouble()) + HLG_C).toFloat()
        }.coerceIn(0f, 1f)
    }

    private const val HLG_A = 0.17883277f
    private const val HLG_B = 0.28466892f
    private const val HLG_C = 0.55991073f
    /** Maps linear SDR white (1.0) to ~75% HLG signal, leaving highlight headroom to full scale. */
    private const val HLG_SDR_WHITE_SCALE = 0.265f
    private val LN_5 = ln(5.0)
    /** Linear sRGB (D65) -> linear Display P3, so the HLG PNG's cICP primaries=12 tag is accurate. */
    private val SRGB_TO_P3 = floatArrayOf(
        1.3437235f, -0.2807666f, -0.0629570f,
        -0.0814777f, 1.2318578f, -0.1503801f,
        0.0269465f, -0.1533813f, 1.1264348f,
    )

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
