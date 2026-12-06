package com.anycam.mobile.film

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
import kotlin.math.floor
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt

/** CPU port of the baked default FotuFilm ProPhoto-axis LUT pipeline. */
object FilmEngine {
    private const val GRID_N = 33
    private const val CACHE_SIZE = 4
    private const val INV_65535 = 1f / 65535f

    private const val NORMAL_TOP = 2.88f
    private const val AXIS_NORMAL = 0.8f
    private const val HEADROOM_STOPS = 7f
    private const val PP_GAMMA = 1.8f
    private const val INV_PP_GAMMA = 1f / 1.8f
    private const val K_SCENE = 0.18 / 0.0941414

    private val MAGIC = byteArrayOf(0x41, 0x43, 0x46, 0x4c, 0x55, 0x54, 0x30, 0x31)

    // ColorMath owns the ProPhoto/white-point/Bradford constants. These two primaries
    // matrices are copied from anycam/core/color.py because ColorMath does not expose them.
    private val SRGB_TO_XYZ = doubleArrayOf(
        0.4124564, 0.3575761, 0.1804375,
        0.2126729, 0.7151522, 0.0721750,
        0.0193339, 0.1191920, 0.9503041,
    )
    private val P3_TO_XYZ = doubleArrayOf(
        0.4865709, 0.2656677, 0.1982173,
        0.2289746, 0.6917385, 0.0792869,
        0.0000000, 0.0451134, 1.0439444,
    )

    private val CAT_D65_TO_D50 = ColorMath.catBradford(ColorMath.XYZ_D65, ColorMath.XYZ_D50)
    private val CAT_D50_TO_D65 = ColorMath.catBradford(ColorMath.XYZ_D50, ColorMath.XYZ_D65)
    private val SRGB_TO_PROPHOTO = ColorMath.matMul(
        ColorMath.XYZ_TO_PROPHOTO,
        ColorMath.matMul(CAT_D65_TO_D50, SRGB_TO_XYZ),
    )
    private val PP_TO_P3 = floatMatrix(
        ColorMath.matMul(
            ColorMath.matInverse(P3_TO_XYZ),
            ColorMath.matMul(CAT_D50_TO_D65, ColorMath.PROPHOTO_TO_XYZ),
        ),
    )
    private val P3_TO_SRGB = floatMatrix(
        ColorMath.matMul(ColorMath.matInverse(SRGB_TO_XYZ), P3_TO_XYZ),
    )

    private val cacheLock = Any()
    private val luts = LinkedHashMap<String, FilmLut>(8, 0.75f, true)

    /** Loads [filmId] into the four-entry LRU; a cache hit only refreshes its recency. */
    fun load(context: Context, filmId: String) {
        synchronized(cacheLock) {
            if (luts[filmId] != null) return
            val bytes = context.assets.open("film/luts/$filmId.lut").use { it.readBytes() }
            luts[filmId] = decodeLut(bytes, filmId)
            while (luts.size > CACHE_SIZE) {
                val eldest = luts.entries.iterator()
                eldest.next()
                eldest.remove()
            }
        }
    }

    /**
     * Streams full-strength, sRGB-OETF-encoded RGB16 rows. Exposure and white balance are
     * expected to have already been folded into [neutralDisplay] by the caller.
     */
    fun renderSdrRows16(
        rgb16: ShortArray,
        width: Int,
        height: Int,
        neutralDisplay: FloatArray?,
        filmId: String,
        sink: RowSink,
    ) {
        val lut = requireLoaded(filmId)
        require(width > 0 && height > 0) { "Film render dimensions must be positive" }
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

        val cameraToScene = cameraToSceneMatrix(neutralDisplay)
        val row = ShortArray(width * 3)
        val workers = if (width.toLong() * height >= 250_000L) RenderPool.workers else 1
        val renderers = Array(workers) { Renderer(lut, cameraToScene) }
        if (workers == 1) {
            for (y in 0 until height) {
                renderers[0].renderSpan(rgb16, y, 0, width, width, row)
                sink.onRow(y, row)
            }
            return
        }

        val futures = arrayOfNulls<Future<*>>(workers)
        for (y in 0 until height) {
            for (wi in 0 until workers) {
                val x0 = width * wi / workers
                val x1 = width * (wi + 1) / workers
                val renderer = renderers[wi]
                futures[wi] = RenderPool.exec.submit(Callable {
                    renderer.renderSpan(rgb16, y, x0, x1, width, row)
                })
            }
            for (f in futures) f!!.get()
            // Only this thread touches the sink, and only after every segment of y is done.
            sink.onRow(y, row)
        }
    }

    private fun requireLoaded(filmId: String): FilmLut = synchronized(cacheLock) {
        luts[filmId]
            ?: throw IllegalStateException("Film LUT '$filmId' is not loaded; call FilmEngine.load(context, filmId) first")
    }

    private fun cameraToSceneMatrix(neutralDisplay: FloatArray?): FloatArray {
        val cameraToSrgb = if (neutralDisplay == null) {
            doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)
        } else {
            DoubleArray(9) { neutralDisplay[it].toDouble() }
        }
        val cameraToProPhoto = ColorMath.matMul(SRGB_TO_PROPHOTO, cameraToSrgb)
        return FloatArray(9) { (cameraToProPhoto[it] * K_SCENE).toFloat() }
    }

    /** Decodes and validates the exact little-endian ACFLUT01 payload, including no trailing bytes. */
    internal fun decodeLut(bytes: ByteArray, expectedFilmId: String): FilmLut {
        if (bytes.size < 22) throw IOException("Film LUT '$expectedFilmId' is truncated")
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(8)
        buffer.get(magic)
        if (!magic.contentEquals(MAGIC)) throw IOException("Film LUT '$expectedFilmId' has invalid magic")

        val gridN = buffer.int
        if (gridN != GRID_N) throw IOException("Film LUT '$expectedFilmId' has unsupported grid $gridN")
        val idLength = buffer.short.toInt() and 0xffff
        val valueCount = gridN * gridN * gridN * 3
        val expectedSize = 22L + idLength.toLong() + valueCount.toLong() * 2L
        if (bytes.size.toLong() != expectedSize) {
            throw IOException("Film LUT '$expectedFilmId' length ${bytes.size} != $expectedSize")
        }

        val idBytes = ByteArray(idLength)
        buffer.get(idBytes)
        val id = String(idBytes, Charsets.UTF_8)
        if (id != expectedFilmId) {
            throw IOException("Film LUT id '$id' does not match '$expectedFilmId'")
        }
        val grainStrength = buffer.float
        val halationStrength = buffer.float
        val values = FloatArray(valueCount)
        for (i in values.indices) values[i] = halfToFloat(buffer.short.toInt() and 0xffff)
        return FilmLut(gridN, values, grainStrength, halationStrength)
    }

    /** Binary16 conversion kept independent of android.util.Half for local JVM tests. */
    internal fun halfToFloat(half: Int): Float {
        val sign = (half and 0x8000) shl 16
        val exponent = (half ushr 10) and 0x1f
        var mantissa = half and 0x03ff
        if (exponent == 0) {
            if (mantissa == 0) return Float.fromBits(sign)
            var e = -14
            while ((mantissa and 0x0400) == 0) {
                mantissa = mantissa shl 1
                e--
            }
            mantissa = mantissa and 0x03ff
            return Float.fromBits(sign or ((e + 127) shl 23) or (mantissa shl 13))
        }
        if (exponent == 0x1f) {
            return Float.fromBits(sign or 0x7f800000 or (mantissa shl 13))
        }
        return Float.fromBits(sign or ((exponent - 15 + 127) shl 23) or (mantissa shl 13))
    }

    /** Matches film.py scene_to_axis_t, including its branch clamps and 2.88 scene ceiling. */
    internal fun sceneToAxis(x: Float): Float {
        val xc = if (x > 0f) x else 0f
        if (xc <= NORMAL_TOP) {
            val t = (xc / NORMAL_TOP).coerceIn(0f, 1f)
            return AXIS_NORMAL * t.pow(INV_PP_GAMMA).toFloat()
        }
        val hi = AXIS_NORMAL + (1f - AXIS_NORMAL) * log2(xc / NORMAL_TOP) / HEADROOM_STOPS
        return hi.coerceAtMost(1f)
    }

    /** Samples [b][g][r][outRGB], with r fastest, using align_corners=true semantics. */
    internal fun sampleLut(lut: FilmLut, r: Float, g: Float, b: Float, out: FloatArray) {
        val last = lut.gridN - 1
        val rp = r.coerceIn(0f, 1f) * last
        val gp = g.coerceIn(0f, 1f) * last
        val bp = b.coerceIn(0f, 1f) * last
        val r0 = floor(rp).toInt()
        val g0 = floor(gp).toInt()
        val b0 = floor(bp).toInt()
        val r1 = if (r0 < last) r0 + 1 else last
        val g1 = if (g0 < last) g0 + 1 else last
        val b1 = if (b0 < last) b0 + 1 else last
        val tr = rp - r0
        val tg = gp - g0
        val tb = bp - b0
        val n = lut.gridN
        val data = lut.values

        val g00 = g0 * n
        val g01 = g1 * n
        val b0g0 = (b0 * n * n + g00 + r0) * 3
        val b0g0r1 = (b0 * n * n + g00 + r1) * 3
        val b0g1 = (b0 * n * n + g01 + r0) * 3
        val b0g1r1 = (b0 * n * n + g01 + r1) * 3
        val b1g0 = (b1 * n * n + g00 + r0) * 3
        val b1g0r1 = (b1 * n * n + g00 + r1) * 3
        val b1g1 = (b1 * n * n + g01 + r0) * 3
        val b1g1r1 = (b1 * n * n + g01 + r1) * 3

        for (c in 0..2) {
            val x00 = mix(data[b0g0 + c], data[b0g0r1 + c], tr)
            val x01 = mix(data[b0g1 + c], data[b0g1r1 + c], tr)
            val x10 = mix(data[b1g0 + c], data[b1g0r1 + c], tr)
            val x11 = mix(data[b1g1 + c], data[b1g1r1 + c], tr)
            val y0 = mix(x00, x01, tg)
            val y1 = mix(x10, x11, tg)
            out[c] = mix(y0, y1, tb).coerceIn(0f, 1f)
        }
    }

    private class Renderer(lut: FilmLut, cameraToScene: FloatArray) {
        private val lut = lut
        private val m = cameraToScene
        private val encoded = FloatArray(3)

        fun renderSpan(
            rgb16: ShortArray,
            y: Int,
            x0: Int,
            x1: Int,
            width: Int,
            row: ShortArray,
        ) {
            val m0 = m[0]; val m1 = m[1]; val m2 = m[2]
            val m3 = m[3]; val m4 = m[4]; val m5 = m[5]
            val m6 = m[6]; val m7 = m[7]; val m8 = m[8]
            val ppP3 = PP_TO_P3
            val p3Srgb = P3_TO_SRGB
            val encodeTable = ColorEngine.srgbEncodeTable
            var at = (y * width + x0) * 3
            var outAt = x0 * 3
            for (x in x0 until x1) {
                val r = (rgb16[at].toInt() and 0xffff) * INV_65535
                val g = (rgb16[at + 1].toInt() and 0xffff) * INV_65535
                val b = (rgb16[at + 2].toInt() and 0xffff) * INV_65535
                at += 3

                val pr = m0 * r + m1 * g + m2 * b
                val pg = m3 * r + m4 * g + m5 * b
                val pb = m6 * r + m7 * g + m8 * b
                sampleLut(lut, sceneToAxis(pr), sceneToAxis(pg), sceneToAxis(pb), encoded)

                val er = encoded[0].pow(PP_GAMMA)
                val eg = encoded[1].pow(PP_GAMMA)
                val eb = encoded[2].pow(PP_GAMMA)
                val p3r = ppP3[0] * er + ppP3[1] * eg + ppP3[2] * eb
                val p3g = ppP3[3] * er + ppP3[4] * eg + ppP3[5] * eb
                val p3b = ppP3[6] * er + ppP3[7] * eg + ppP3[8] * eb
                val sr = p3Srgb[0] * p3r + p3Srgb[1] * p3g + p3Srgb[2] * p3b
                val sg = p3Srgb[3] * p3r + p3Srgb[4] * p3g + p3Srgb[5] * p3b
                val sb = p3Srgb[6] * p3r + p3Srgb[7] * p3g + p3Srgb[8] * p3b
                row[outAt] = encode16(sr, encodeTable)
                row[outAt + 1] = encode16(sg, encodeTable)
                row[outAt + 2] = encode16(sb, encodeTable)
                outAt += 3
            }
        }
    }

    private fun encode16(linear: Float, encodeTable: FloatArray): Short {
        val index = (linear.coerceIn(0f, 1f) * 65535f).toInt()
        return (encodeTable[index] * 65535f).roundToInt().toShort()
    }

    private fun mix(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    private fun floatMatrix(m: DoubleArray): FloatArray = FloatArray(9) { m[it].toFloat() }
}

internal class FilmLut(
    val gridN: Int,
    val values: FloatArray,
    val grainStrength: Float,
    val halationStrength: Float,
)
