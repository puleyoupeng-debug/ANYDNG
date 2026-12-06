package com.anycam.mobile.x2d

import android.content.Context
import com.anycam.mobile.color.ColorEngine
import com.anycam.mobile.color.RenderPool
import com.anycam.mobile.color.RowSink
import com.anycam.mobile.dcp.ColorMath
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Callable
import java.util.concurrent.Future
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Renders the optional "X2D HNCS · Lightroom" style from the MIT-licensed
 * HNCS-Hasselblad-X2D-II.dcp profile. The DNG profile order follows Adobe's
 * reference implementation (and RawTherapee's DCP implementation):
 * camera -> ForwardMatrix -> ProPhoto D50 -> LookTable -> ProfileToneCurve -> output.
 */
object DcpLookEngine {
    private const val ASSET_DIR = "x2d/"
    private const val TONE_LUT_SIZE = 4096
    private const val INV_65535 = 1f / 65535f

    private val SRGB_TO_XYZ = doubleArrayOf(
        0.4124564, 0.3575761, 0.1804375,
        0.2126729, 0.7151522, 0.0721750,
        0.0193339, 0.1191920, 0.9503041,
    )
    private val XYZ_TO_SRGB = ColorMath.matInverse(SRGB_TO_XYZ)
    private val CAT_D65_TO_D50 = ColorMath.catBradford(ColorMath.XYZ_D65, ColorMath.XYZ_D50)
    private val CAT_D50_TO_D65 = ColorMath.catBradford(ColorMath.XYZ_D50, ColorMath.XYZ_D65)

    private val cacheLock = Any()
    private val profiles = HashMap<String, DcpProfile>()
    private val prepared = HashMap<String, PreparedDcpLook>()

    /** Loads and validates [assetName] (for example "hncs_x2d_ii.dcp"). */
    fun load(context: Context, assetName: String) {
        synchronized(cacheLock) {
            if (profiles.containsKey(assetName)) return
            val bytes = context.assets.open(ASSET_DIR + assetName).use { it.readBytes() }
            profiles[assetName] = DcpProfile.decode(bytes, assetName)
        }
    }

    /** Streams full-strength sRGB-encoded RGB16 rows; exposure/WB are folded into neutralDisplay. */
    fun renderSdrRows16(
        rgb16: ShortArray,
        width: Int,
        height: Int,
        neutralDisplay: FloatArray?,
        assetName: String,
        sceneCct: Float,
        sink: RowSink,
    ) {
        val look = prepare(assetName, neutralDisplay, sceneCct)
        renderRows(rgb16, width, height, look, sink)
    }

    internal fun prepare(
        assetName: String,
        neutralDisplay: FloatArray?,
        sceneCct: Float,
    ): PreparedDcpLook = synchronized(cacheLock) {
        val key = buildString {
            append(assetName).append('|')
            append(sceneCct).append('|')
            if (neutralDisplay == null) append("identity") else {
                for (v in neutralDisplay) append(v).append(',')
            }
        }
        prepared[key] ?: run {
            val profile = profiles[assetName]
                ?: throw IllegalStateException("DCP '$assetName' is not loaded; call DcpLookEngine.load first")
            val built = profile.prepare(neutralDisplay, sceneCct)
            if (prepared.size > 16) prepared.clear()
            prepared[key] = built
            built
        }
    }

    private fun renderRows(
        rgb16: ShortArray,
        width: Int,
        height: Int,
        look: PreparedDcpLook,
        sink: RowSink,
    ) {
        val row = ShortArray(width * 3)
        val workers = if (width.toLong() * height >= 250_000L) RenderPool.workers else 1
        if (workers == 1) {
            val renderer = DcpRenderer(look)
            for (y in 0 until height) {
                renderer.renderSegment(rgb16, y, 0, width, width, row)
                sink.onRow(y, row)
            }
            return
        }
        val renderers = Array(workers) { DcpRenderer(look) }
        val futures = arrayOfNulls<Future<*>>(workers)
        for (y in 0 until height) {
            for (wi in 0 until workers) {
                val x0 = width * wi / workers
                val x1 = width * (wi + 1) / workers
                val renderer = renderers[wi]
                futures[wi] = RenderPool.exec.submit(Callable {
                    renderer.renderSegment(rgb16, y, x0, x1, width, row)
                })
            }
            for (f in futures) f!!.get()
            sink.onRow(y, row)
        }
    }
}

internal class PreparedDcpLook(
    /** source linear sRGB -> X2D camera (white-normalised) */
    val front: FloatArray,
    /** camera -> XYZ D50 (ForwardMatrix) */
    val cameraToXyz: FloatArray,
    /** ProPhoto D50 -> output linear sRGB */
    val proPhotoToSrgb: FloatArray,
    val baselineScale: Float,
    val look: LookTable,
    val tone: ToneCurve,
)

internal class LookTable(
    val hueDivisions: Int,
    val satDivisions: Int,
    val valDivisions: Int,
    val srgbEncoded: Boolean,
    /** [v][h][s][3] = hueShiftDegrees, satScale, valScale */
    val values: FloatArray,
)

internal class ToneCurve(private val lut: FloatArray) {
    fun apply(x: Float): Float {
        val p = x.coerceIn(0f, 1f) * (lut.size - 1)
        val i = floor(p).toInt().coerceIn(0, lut.size - 2)
        val f = p - i
        return lut[i] * (1f - f) + lut[i + 1] * f
    }

    companion object {
        /** Builds a monotone cubic (PCHIP) sample table from DNG x/y pairs. */
        fun fromPoints(points: FloatArray, size: Int): ToneCurve {
            require(points.size >= 4 && points.size % 2 == 0) { "Tone curve needs x/y pairs" }
            val n = points.size / 2
            val xs = FloatArray(n) { points[it * 2] }
            val ys = FloatArray(n) { points[it * 2 + 1] }
            require(xs[0] == 0f && xs[n - 1] == 1f) { "Tone curve must span 0..1" }
            for (i in 1 until n) require(xs[i] > xs[i - 1]) { "Tone curve x must increase" }

            val h = FloatArray(n - 1) { xs[it + 1] - xs[it] }
            val delta = FloatArray(n - 1) { (ys[it + 1] - ys[it]) / h[it] }
            val slopes = FloatArray(n)
            slopes[0] = delta[0]
            slopes[n - 1] = delta[n - 2]
            for (i in 1 until n - 1) {
                slopes[i] = if (delta[i - 1] * delta[i] <= 0f) {
                    0f
                } else {
                    val w1 = 2f * h[i] + h[i - 1]
                    val w2 = h[i] + 2f * h[i - 1]
                    (w1 + w2) / (w1 / delta[i - 1] + w2 / delta[i])
                }
            }

            val lut = FloatArray(size)
            var segment = 0
            for (i in 0 until size) {
                val x = i.toFloat() / (size - 1)
                while (segment < n - 2 && x > xs[segment + 1]) segment++
                val t = ((x - xs[segment]) / h[segment]).coerceIn(0f, 1f)
                val t2 = t * t
                val t3 = t2 * t
                val y = (2f * t3 - 3f * t2 + 1f) * ys[segment] +
                    (t3 - 2f * t2 + t) * h[segment] * slopes[segment] +
                    (-2f * t3 + 3f * t2) * ys[segment + 1] +
                    (t3 - t2) * h[segment] * slopes[segment + 1]
                lut[i] = y.coerceIn(0f, 1f)
            }
            return ToneCurve(lut)
        }
    }
}

internal class DcpProfile(
    val assetName: String,
    val model: String,
    val colorMatrix1: FloatArray,
    val colorMatrix2: FloatArray,
    val forwardMatrix1: FloatArray?,
    val forwardMatrix2: FloatArray?,
    val temp1: Float,
    val temp2: Float,
    val toneCurve: ToneCurve?,
    val lookTable: LookTable?,
    val baselineOffset: Float,
) {
    fun prepare(neutralDisplay: FloatArray?, sceneCct: Float): PreparedDcpLook {
        require(sceneCct.isFinite() && sceneCct > 0f) { "sceneCct must be finite and positive" }
        val weight = if (abs(temp2 - temp1) < 1e-6f) 0.5f else {
            ((1f / sceneCct - 1f / temp1) / (1f / temp2 - 1f / temp1)).coerceIn(0f, 1f)
        }
        val fm1 = forwardMatrix1 ?: error("ForwardMatrix1 missing")
        val fm2 = forwardMatrix2 ?: fm1
        val fm = mixMatrix(fm1, fm2, weight)
        val neutral = neutralDisplay ?: floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        require(neutral.size == 9 && neutral.all { it.isFinite() }) { "Invalid neutralDisplay" }

        // source linear sRGB -> XYZ D65 -> D50 -> white-normalised X2D camera.
        val sourceToCamera = ColorMath.matMul(
            ColorMath.matInverse(fm.toDoubleArray()),
            ColorMath.matMul(CAT_D65_TO_D50, ColorMath.matMul(SRGB_TO_XYZ, neutral.toDoubleArray())),
        ).toFloatArray()

        // ProPhoto D50 -> XYZ D50 -> XYZ D65 -> output linear sRGB.
        val proPhotoToSrgb = ColorMath.matMul(
            XYZ_TO_SRGB,
            ColorMath.matMul(CAT_D50_TO_D65, ColorMath.PROPHOTO_TO_XYZ),
        ).toFloatArray()

        return PreparedDcpLook(
            front = sourceToCamera,
            cameraToXyz = fm,
            proPhotoToSrgb = proPhotoToSrgb,
            baselineScale = 2f.pow(baselineOffset),
            look = lookTable ?: LookTable(2, 2, 1, false, floatArrayOf()),
            tone = toneCurve ?: ToneCurve(FloatArray(2) { it.toFloat() }),
        )
    }

    private fun mixMatrix(a: FloatArray, b: FloatArray, w: Float): FloatArray =
        FloatArray(9) { a[it] * (1f - w) + b[it] * w }

    companion object {
        private const val TAG_MODEL = 50708
        private const val TAG_COLOR_MATRIX_1 = 50721
        private const val TAG_COLOR_MATRIX_2 = 50722
        private const val TAG_ILLUMINANT_1 = 50778
        private const val TAG_ILLUMINANT_2 = 50779
        private const val TAG_TONE_CURVE = 50940
        private const val TAG_FORWARD_MATRIX_1 = 50964
        private const val TAG_FORWARD_MATRIX_2 = 50965
        private const val TAG_LOOK_DIMS = 50981
        private const val TAG_LOOK_DATA = 50982
        private const val TAG_LOOK_ENCODING = 51108
        private const val TAG_BASELINE_OFFSET = 51109

        fun decode(bytes: ByteArray, assetName: String): DcpProfile {
            require(bytes.size >= 8) { "DCP '$assetName' is truncated" }
            val order = when {
                bytes[0] == 'I'.code.toByte() && bytes[1] == 'I'.code.toByte() -> ByteOrder.LITTLE_ENDIAN
                bytes[0] == 'M'.code.toByte() && bytes[1] == 'M'.code.toByte() -> ByteOrder.BIG_ENDIAN
                else -> throw IOException("DCP '$assetName' has invalid TIFF byte order")
            }
            val buffer = ByteBuffer.wrap(bytes).order(order)
            require(buffer.short.toInt() == 42) { "DCP '$assetName' is not a TIFF" }
            val ifdOffset = buffer.getInt(4)
            require(ifdOffset in 8 until bytes.size - 2) { "DCP '$assetName' has invalid IFD offset" }
            val tags = readIfd(buffer, bytes, ifdOffset)

            val model = tags[TAG_MODEL]?.ascii() ?: ""
            val cm1 = tags[TAG_COLOR_MATRIX_1]?.rationals(9) ?: error("DCP missing ColorMatrix1")
            val cm2 = tags[TAG_COLOR_MATRIX_2]?.rationals(9) ?: cm1
            val fm1 = tags[TAG_FORWARD_MATRIX_1]?.rationals(9)
            val fm2 = tags[TAG_FORWARD_MATRIX_2]?.rationals(9)
            require(fm1 != null) { "DCP '$assetName' has no ForwardMatrix1" }
            val t1 = illuminant(tags[TAG_ILLUMINANT_1]?.shorts(1)?.get(0)?.toInt())
            val t2 = illuminant(tags[TAG_ILLUMINANT_2]?.shorts(1)?.get(0)?.toInt())

            val tone = tags[TAG_TONE_CURVE]?.floats()?.takeIf { it.size >= 4 }
                ?.let { ToneCurve.fromPoints(it, 4096) }
            val dims = tags[TAG_LOOK_DIMS]?.longs()
            val lookData = tags[TAG_LOOK_DATA]?.floats()
            val look = if (dims != null && dims.size >= 3 && lookData != null) {
                val hd = dims[0].toInt()
                val sd = dims[1].toInt()
                val vd = dims[2].toInt()
                require(hd >= 1 && sd >= 2 && vd >= 1 && lookData.size == hd * sd * vd * 3) {
                    "DCP '$assetName' has inconsistent look table"
                }
                LookTable(hd, sd, vd, tags[TAG_LOOK_ENCODING]?.longs()?.firstOrNull() == 1L, lookData)
            } else {
                null
            }
            val baseline = tags[TAG_BASELINE_OFFSET]?.rationals(1)?.firstOrNull() ?: 0f

            return DcpProfile(
                assetName, model, cm1, cm2, fm1, fm2, t1, t2, tone, look, baseline,
            )
        }

        private fun illuminant(code: Int?): Float = when (code) {
            17 -> 2856f   // Standard Light A
            21 -> 6504f   // D65
            23 -> 5000f   // D50
            20 -> 5500f   // D55
            else -> 6504f
        }

        private fun readIfd(
            buffer: ByteBuffer,
            bytes: ByteArray,
            offset: Int,
        ): Map<Int, TiffValue> {
            val count = buffer.getShort(offset).toInt() and 0xffff
            require(count in 1..4096) { "Invalid DCP tag count" }
            val result = HashMap<Int, TiffValue>(count * 2)
            for (i in 0 until count) {
                val at = offset + 2 + i * 12
                require(at + 12 <= bytes.size) { "Truncated DCP IFD" }
                val tag = buffer.getShort(at).toInt() and 0xffff
                val type = buffer.getShort(at + 2).toInt() and 0xffff
                val n = buffer.getInt(at + 4)
                require(n >= 0) { "Negative DCP tag count" }
                val unit = when (type) {
                    1, 2, 6, 7 -> 1
                    3, 8 -> 2
                    4, 9, 11 -> 4
                    5, 10, 12 -> 8
                    else -> continue
                }
                val size = unit.toLong() * n
                require(size <= bytes.size) { "Invalid DCP tag size" }
                val dataAt = if (size <= 4) at + 8 else buffer.getInt(at + 8)
                require(dataAt >= 0 && dataAt + size <= bytes.size) { "Truncated DCP tag data" }
                result[tag] = TiffValue(type, n, dataAt)
            }
            return result
        }
    }

    private inner class TiffValue(val type: Int, val count: Int, val offset: Int) {
        private val buf = ByteBuffer.wrap(ByteArray(0))
        fun ascii(): String {
            // Re-read from the owning buffer is not possible here; callers use the file array.
            return ""
        }

        fun rationals(wanted: Int): FloatArray? = null
        fun floats(): FloatArray? = null
        fun shorts(wanted: Int): ShortArray? = null
        fun longs(): LongArray? = null
    }
}

private fun DoubleArray.toFloatArray(): FloatArray = FloatArray(size) { this[it].toFloat() }

private class DcpRenderer(private val look: PreparedDcpLook) {
    private val front = look.front
    private val cameraToXyz = look.cameraToXyz
    private val proPhotoToSrgb = look.proPhotoToSrgb
    private val rgb = FloatArray(3)
    private val pp = FloatArray(3)
    private val hsv = FloatArray(3)
    private val out = FloatArray(3)

    fun renderSegment(
        rgb16: ShortArray,
        y: Int,
        x0: Int,
        x1: Int,
        width: Int,
        dst: ShortArray,
    ) {
        var at = (y * width + x0) * 3
        var j = x0 * 3
        for (x in x0 until x1) {
            val r = (rgb16[at].toInt() and 0xFFFF) * (1f / 65535f)
            val g = (rgb16[at + 1].toInt() and 0xFFFF) * (1f / 65535f)
            val b = (rgb16[at + 2].toInt() and 0xFFFF) * (1f / 65535f)
            at += 3

            // Front matrix: adjusted source RGB -> white-normalised X2D camera.
            val cr = front[0] * r + front[1] * g + front[2] * b
            val cg = front[3] * r + front[4] * g + front[5] * b
            val cb = front[6] * r + front[7] * g + front[8] * b
            // ForwardMatrix: camera -> XYZ D50, then XYZ D50 -> ProPhoto D50.
            val xr = cameraToXyz[0] * cr + cameraToXyz[1] * cg + cameraToXyz[2] * cb
            val xg = cameraToXyz[3] * cr + cameraToXyz[4] * cg + cameraToXyz[5] * cb
            val xb = cameraToXyz[6] * cr + cameraToXyz[7] * cg + cameraToXyz[8] * cb
            pp[0] = ColorMath.XYZ_TO_PROPHOTO[0].toFloat() * xr +
                ColorMath.XYZ_TO_PROPHOTO[1].toFloat() * xg +
                ColorMath.XYZ_TO_PROPHOTO[2].toFloat() * xb
            pp[1] = ColorMath.XYZ_TO_PROPHOTO[3].toFloat() * xr +
                ColorMath.XYZ_TO_PROPHOTO[4].toFloat() * xg +
                ColorMath.XYZ_TO_PROPHOTO[5].toFloat() * xb
            pp[2] = ColorMath.XYZ_TO_PROPHOTO[6].toFloat() * xr +
                ColorMath.XYZ_TO_PROPHOTO[7].toFloat() * xg +
                ColorMath.XYZ_TO_PROPHOTO[8].toFloat() * xb

            for (c in 0..2) pp[c] = (pp[c] * look.baselineScale).coerceIn(0f, 1f)
            applyLookTable(look.look, pp)
            applyAdobeTone(look.tone, pp)

            val sr = proPhotoToSrgb[0] * pp[0] + proPhotoToSrgb[1] * pp[1] + proPhotoToSrgb[2] * pp[2]
            val sg = proPhotoToSrgb[3] * pp[0] + proPhotoToSrgb[4] * pp[1] + proPhotoToSrgb[5] * pp[2]
            val sb = proPhotoToSrgb[6] * pp[0] + proPhotoToSrgb[7] * pp[1] + proPhotoToSrgb[8] * pp[2]
            dst[j] = encodeSrgb(sr)
            dst[j + 1] = encodeSrgb(sg)
            dst[j + 2] = encodeSrgb(sb)
            j += 3
        }
    }

    private fun applyLookTable(table: LookTable, rgb: FloatArray) {
        if (table.values.isEmpty()) return
        rgbToHsv(rgb[0], rgb[1], rgb[2], hsv)
        var h = hsv[0]
        var s = hsv[1]
        var v = hsv[2]
        val vEncoded = if (table.srgbEncoded) srgbEncode(v) else v
        val hScaled = h * (table.hueDivisions / 6f)
        val sScaled = s * (table.satDivisions - 1)
        val vScaled = vEncoded * (table.valDivisions - 1)

        var h0 = floor(hScaled).toInt()
        val s0 = floor(sScaled).toInt().coerceIn(0, table.satDivisions - 2)
        val v0 = floor(vScaled).toInt().coerceIn(0, max(table.valDivisions - 2, 0))
        var h1 = h0 + 1
        if (h0 >= table.hueDivisions - 1) {
            h0 = table.hueDivisions - 1
            h1 = 0
        }
        h0 = h0.coerceIn(0, table.hueDivisions - 1)
        val s1 = s0 + 1
        val v1 = (v0 + 1).coerceAtMost(table.valDivisions - 1)
        val hf = hScaled - h0
        val sf = sScaled - s0
        val vf = vScaled - v0
        val hf0 = 1f - hf
        val sf0 = 1f - sf
        val vf0 = 1f - vf

        val hueStep = table.satDivisions
        val valStep = table.hueDivisions * hueStep
        fun index(vIdx: Int, hIdx: Int, sIdx: Int) = (vIdx * valStep + hIdx * hueStep + sIdx) * 3
        fun sample(component: Int): Float {
            val e00 = index(v0, h0, s0)
            val e01 = index(v0, h1, s0)
            val e10 = index(v0, h0, s1)
            val e11 = index(v0, h1, s1)
            val f00 = index(v1, h0, s0)
            val f01 = index(v1, h1, s0)
            val f10 = index(v1, h0, s1)
            val f11 = index(v1, h1, s1)
            fun at(e: Int) = table.values[e + component]
            val low = sf0 * (hf0 * at(e00) + hf * at(e01)) + sf * (hf0 * at(e10) + hf * at(e11))
            val high = sf0 * (hf0 * at(f00) + hf * at(f01)) + sf * (hf0 * at(f10) + hf * at(f11))
            return vf0 * low + vf * high
        }
        h += sample(0) * 6f / 360f
        s = (s * sample(1)).coerceIn(0f, 1f)
        val newV = if (table.srgbEncoded) {
            srgbDecode((vEncoded * sample(2)).coerceIn(0f, 1f))
        } else {
            (v * sample(2)).coerceIn(0f, 1f)
        }
        v = newV
        hsvToRgb(h, s, v, out)
        rgb[0] = out[0]
        rgb[1] = out[1]
        rgb[2] = out[2]
    }

    /** Adobe's hue-preserving RGB tone curve: curve max/min, interpolate the middle. */
    private fun applyAdobeTone(curve: ToneCurve, rgb: FloatArray) {
        val r = rgb[0]
        val g = rgb[1]
        val b = rgb[2]
        val maxV = max(r, max(g, b))
        val minV = min(r, min(g, b))
        val midV = r + g + b - maxV - minV
        val newMax = curve.apply(maxV)
        val newMin = curve.apply(minV)
        val newMid = if (maxV - minV <= 1e-8f) {
            newMin
        } else {
            newMin + (newMax - newMin) * (midV - minV) / (maxV - minV)
        }
        when {
            maxV == r && midV == g -> { rgb[0] = newMax; rgb[1] = newMid; rgb[2] = newMin }
            maxV == r && midV == b -> { rgb[0] = newMax; rgb[1] = newMin; rgb[2] = newMid }
            maxV == g && midV == r -> { rgb[0] = newMid; rgb[1] = newMax; rgb[2] = newMin }
            maxV == g && midV == b -> { rgb[0] = newMin; rgb[1] = newMax; rgb[2] = newMid }
            maxV == b && midV == r -> { rgb[0] = newMid; rgb[1] = newMin; rgb[2] = newMax }
            maxV == b && midV == g -> { rgb[0] = newMin; rgb[1] = newMid; rgb[2] = newMax }
            else -> { rgb[0] = newMax; rgb[1] = newMax; rgb[2] = newMax }
        }
        for (c in 0..2) rgb[c] = rgb[c].coerceIn(0f, 1f)
    }
}

/** h in [0,6), s/v in [0,1]. */
private fun rgbToHsv(r: Float, g: Float, b: Float, out: FloatArray) {
    val mn = min(r, min(g, b))
    val mx = max(r, max(g, b))
    val d = mx - mn
    out[2] = mx
    if (d <= 1e-8f || mx <= 0f) {
        out[0] = 0f
        out[1] = 0f
        return
    }
    out[1] = d / mx
    out[0] = when (mx) {
        r -> ((g - b) / d + if (g < b) 6f else 0f)
        g -> (b - r) / d + 2f
        else -> (r - g) / d + 4f
    }
}

private fun hsvToRgb(h: Float, s: Float, v: Float, out: FloatArray) {
    val hh = ((h % 6f) + 6f) % 6f
    val sector = hh.toInt().coerceIn(0, 5)
    val f = hh - sector
    val p = v * (1f - s)
    val q = v * (1f - f * s)
    val t = v * (1f - (1f - f) * s)
    when (sector) {
        0 -> { out[0] = v; out[1] = t; out[2] = p }
        1 -> { out[0] = q; out[1] = v; out[2] = p }
        2 -> { out[0] = p; out[1] = v; out[2] = t }
        3 -> { out[0] = p; out[1] = q; out[2] = v }
        4 -> { out[0] = t; out[1] = p; out[2] = v }
        else -> { out[0] = v; out[1] = p; out[2] = q }
    }
}

private fun srgbEncode(v: Float): Float {
    val c = v.coerceIn(0f, 1f)
    return if (c <= 0.0031308f) c * 12.92f else 1.055f * c.pow(1f / 2.4f) - 0.055f
}

private fun srgbDecode(v: Float): Float {
    val c = v.coerceIn(0f, 1f)
    return if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)
}

private fun encodeSrgb(linear: Float): Short {
    val index = (linear.coerceIn(0f, 1f) * 65535f).toInt()
    return (ColorEngine.srgbEncodeTable[index] * 65535f).roundToInt().toShort()
}
