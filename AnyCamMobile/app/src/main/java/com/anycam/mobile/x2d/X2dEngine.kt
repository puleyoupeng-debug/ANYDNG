package com.anycam.mobile.x2d

import android.content.Context
import com.anycam.mobile.color.ColorEngine
import com.anycam.mobile.color.RenderPool
import com.anycam.mobile.color.RowSink
import com.anycam.mobile.dcp.ColorMath
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Callable
import java.util.concurrent.Future
import java.util.zip.DataFormatException
import java.util.zip.Inflater
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

private const val HLG_A = 0.17883277
private const val HLG_B = 0.28466892
private const val HLG_C = 0.55991073
private const val HDR_MAX_GAIN = 10000.0 / 203.0
private const val HNCS_HDR_PEAK = 10.23
private const val GAMMA_HASS = 563.0 / 256.0
private const val K_SCENE = 0.18 / 0.0941414
private val GREY_SCENE = 0.18 * ((exp((0.75 - HLG_C) / HLG_A) + HLG_B) / 12.0)
private val HDR_RGB_LIMIT = HDR_MAX_GAIN.pow(1.0 / GAMMA_HASS)
private const val CC_GRAY_LOW = 0.005f
private const val CC_GRAY_HIGH = 0.07f
private const val CC_DARK_DROP = 0.123f
private const val CC_DARK_LUMA_LIMIT = 15500.0f / 65535.0f
private const val INV_65535 = 1.0f / 65535.0f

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
private val XYZ_D50_TO_HASS = doubleArrayOf(
    1.768049, -0.490119, -0.260191,
    -0.805970, 1.750069, 0.032788,
    0.034066, -0.093962, 1.286342,
)
private val HASS_TO_XYZ_D50 = ColorMath.matInverse(XYZ_D50_TO_HASS)
private val CAT_D50_TO_D65 = ColorMath.catBradford(ColorMath.XYZ_D50, ColorMath.XYZ_D65)
private val CAT_D65_TO_D50 = ColorMath.catBradford(ColorMath.XYZ_D65, ColorMath.XYZ_D50)
private val HASS_TO_P3 = ColorMath.matMul(
    ColorMath.matInverse(P3_TO_XYZ),
    ColorMath.matMul(CAT_D50_TO_D65, HASS_TO_XYZ_D50),
).toFloatArray()
private val P3_TO_SRGB = ColorMath.matMul(ColorMath.matInverse(SRGB_TO_XYZ), P3_TO_XYZ).toFloatArray()
private val SRGB_TO_P3 = ColorMath.matMul(ColorMath.matInverse(P3_TO_XYZ), SRGB_TO_XYZ).toFloatArray()
private val P3_LUMA = floatArrayOf(0.2289746f, 0.6917385f, 0.0792869f)

private const val KR = 0.2989
private const val KG = 0.5866
private const val KB = 0.1145
private val RGB_TO_YCC = doubleArrayOf(
    KR, KG, KB,
    -KR / (2.0 * (1.0 - KB)), -KG / (2.0 * (1.0 - KB)), 0.5,
    0.5, -KG / (2.0 * (1.0 - KR)), -KB / (2.0 * (1.0 - KR)),
).toFloatArray()
private val YCC_TO_RGB = ColorMath.matInverse(
    doubleArrayOf(
        KR, KG, KB,
        -KR / (2.0 * (1.0 - KB)), -KG / (2.0 * (1.0 - KB)), 0.5,
        0.5, -KG / (2.0 * (1.0 - KR)), -KB / (2.0 * (1.0 - KR)),
    ),
).toFloatArray()

// Robertson 1968 31-row isotherm table: mired, u, v, slope.
private val ROB_TABLE = doubleArrayOf(
    0.0, 0.18006, 0.26352, -0.24341, 10.0, 0.18066, 0.26589, -0.25479,
    20.0, 0.18133, 0.26846, -0.26876, 30.0, 0.18208, 0.27119, -0.28539,
    40.0, 0.18293, 0.27407, -0.30470, 50.0, 0.18388, 0.27709, -0.32675,
    60.0, 0.18494, 0.28021, -0.35156, 70.0, 0.18611, 0.28342, -0.37915,
    80.0, 0.18740, 0.28668, -0.40955, 90.0, 0.18880, 0.28997, -0.44278,
    100.0, 0.19032, 0.29326, -0.47888, 125.0, 0.19462, 0.30141, -0.58204,
    150.0, 0.19962, 0.30921, -0.70471, 175.0, 0.20525, 0.31647, -0.84901,
    200.0, 0.21142, 0.32312, -1.01820, 225.0, 0.21807, 0.32909, -1.21680,
    250.0, 0.22511, 0.33439, -1.45120, 275.0, 0.23247, 0.33904, -1.72980,
    300.0, 0.24010, 0.34308, -2.06370, 325.0, 0.24702, 0.34655, -2.46810,
    350.0, 0.25591, 0.34951, -2.96410, 375.0, 0.26400, 0.35200, -3.58140,
    400.0, 0.27218, 0.35407, -4.36330, 425.0, 0.28039, 0.35577, -5.37620,
    450.0, 0.28863, 0.35714, -6.72620, 475.0, 0.29685, 0.35823, -8.59550,
    500.0, 0.30505, 0.35907, -11.3240, 525.0, 0.31320, 0.35968, -15.6280,
    550.0, 0.32129, 0.36011, -23.3250, 575.0, 0.32931, 0.36038, -40.7700,
    600.0, 0.33724, 0.36051, -116.450,
)

private data class HsCoefficients(
    val x1: Float,
    val x2: Float,
    val pa: Float,
    val pb: Float,
    val pc: Float,
    val la: Float,
    val lb: Float,
    val pha: Float,
    val phb: Float,
    val phc: Float,
)

private val HS = run {
    val x1 = 0.0083466849774929425
    val x2 = 0.0203
    val y2 = 2.0.pow(0.6) * x2
    val pa = (y2 - x1 - 0.01195331502250706) / 0.00014288174002729295
    val pb = 1.0 - 2.0 * pa * x1
    val pc = x1 - pa * x1 * x1 - pb * x1
    val c0 = 0.020284740745262004
    val xmm4 = pa * c0 * c0 + pb * c0 + pc
    val la = (y2 - xmm4) / 1.5259254737998162e-05
    val lb = xmm4 - la * c0
    val pha = ((1.0 - y2) - 0.9797 * la) / 0.95981209
    val phb = la - 2.0 * pha * x2
    val phc = y2 - pha * x2 * x2 - phb * x2
    HsCoefficients(
        x1.toFloat(), x2.toFloat(), pa.toFloat(), pb.toFloat(), pc.toFloat(),
        la.toFloat(), lb.toFloat(), pha.toFloat(), phb.toFloat(), phc.toFloat(),
    )
}

/** Hasselblad X2D II HNCS asset renderer. */
object X2dEngine {
    private const val ASSET_PATH = "x2d/hasselblad_x2d.bin"

    @Volatile
    private var parsed: X2dAsset? = null

    /** Loads and atomically publishes the parsed asset; repeat calls are no-ops. */
    fun load(context: Context) {
        if (parsed != null) return
        synchronized(this) {
            if (parsed == null) {
                val bytes = context.assets.open(ASSET_PATH).use { it.readBytes() }
                parsed = X2dAssetDecoder.decode(bytes)
            }
        }
    }

    /** Streams full-strength sRGB-encoded RGB16 rows; exposure/WB are folded into neutralDisplay. */
    fun renderSdrRows16(
        rgb16: ShortArray,
        width: Int,
        height: Int,
        neutralDisplay: FloatArray?,
        lookName: String,
        sceneCct: Float,
        sink: RowSink,
    ) {
        renderSdrRows16(requireLoaded(), rgb16, width, height, neutralDisplay, lookName, sceneCct, sink)
    }

    internal fun renderSdrRows16(
        asset: X2dAsset,
        rgb16: ShortArray,
        width: Int,
        height: Int,
        neutralDisplay: FloatArray?,
        lookName: String,
        sceneCct: Float,
        sink: RowSink,
    ) {
        validateInput(rgb16, width, height, neutralDisplay, sceneCct)
        val look = prepareLook(asset, neutralDisplay, lookName, sceneCct)
        renderRows(rgb16, width, height, look, sink)
    }

    /**
     * Streams Display P3 HLG RGB16 rows (cICP primaries=12, transfer=18 at the writer).
     * Strength blends the HNCS render with the adjusted source in Display P3 linear
     * light before HLG encoding.
     */
    fun renderHlgRows16(
        rgb16: ShortArray,
        width: Int,
        height: Int,
        neutralDisplay: FloatArray?,
        lookName: String,
        sceneCct: Float,
        strength: Float,
        sink: RowSink,
    ) {
        renderHlgRows16(
            requireLoaded(), rgb16, width, height, neutralDisplay, lookName, sceneCct, strength, sink,
        )
    }

    internal fun renderHlgRows16(
        asset: X2dAsset,
        rgb16: ShortArray,
        width: Int,
        height: Int,
        neutralDisplay: FloatArray?,
        lookName: String,
        sceneCct: Float,
        strength: Float,
        sink: RowSink,
    ) {
        validateInput(rgb16, width, height, neutralDisplay, sceneCct)
        require(strength.isFinite()) { "X2D HLG strength must be finite" }
        val look = prepareLook(asset, neutralDisplay, lookName, sceneCct)
        val neutralP3 = neutralDisplayToP3(neutralDisplay)
        renderHlgRows(rgb16, width, height, look, neutralP3, strength.coerceIn(0f, 1f), sink)
    }

    private fun requireLoaded(): X2dAsset = parsed
        ?: throw IllegalStateException("X2D look is not loaded; call X2dEngine.load(context) first")

    private fun validateInput(
        rgb16: ShortArray,
        width: Int,
        height: Int,
        neutralDisplay: FloatArray?,
        sceneCct: Float,
    ) {
        require(width > 0 && height > 0) { "X2D render dimensions must be positive" }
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
        require(sceneCct.isFinite() && sceneCct > 0f) { "sceneCct must be finite and positive" }
    }

    private fun neutralDisplayToP3(neutralDisplay: FloatArray?): FloatArray {
        val m = neutralDisplay ?: floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        val srgbToP3 = DoubleArray(9) { SRGB_TO_P3[it].toDouble() }
        return ColorMath.matMul(srgbToP3, DoubleArray(9) { m[it].toDouble() }).toFloatArray()
    }

    private fun renderRows(
        rgb16: ShortArray,
        width: Int,
        height: Int,
        look: PreparedLook,
        sink: RowSink,
    ) {
        val row = ShortArray(width * 3)
        val workers = if (width.toLong() * height >= 250_000L) RenderPool.workers else 1
        if (workers == 1) {
            val renderer = HncsRenderer(look)
            for (y in 0 until height) {
                renderer.renderSdrSegment(rgb16, y, 0, width, width, row)
                sink.onRow(y, row)
            }
            return
        }
        val renderers = Array(workers) { HncsRenderer(look) }
        val futures = arrayOfNulls<Future<*>>(workers)
        for (y in 0 until height) {
            for (wi in 0 until workers) {
                val x0 = width * wi / workers
                val x1 = width * (wi + 1) / workers
                val renderer = renderers[wi]
                futures[wi] = RenderPool.exec.submit(Callable {
                    renderer.renderSdrSegment(rgb16, y, x0, x1, width, row)
                })
            }
            for (f in futures) f!!.get()
            // All worker writes finish before this caller-thread, ordered sink call.
            sink.onRow(y, row)
        }
    }

    private fun renderHlgRows(
        rgb16: ShortArray,
        width: Int,
        height: Int,
        look: PreparedLook,
        neutralP3: FloatArray,
        strength: Float,
        sink: RowSink,
    ) {
        val row = ShortArray(width * 3)
        val workers = if (width.toLong() * height >= 250_000L) RenderPool.workers else 1
        if (workers == 1) {
            val renderer = HncsRenderer(look)
            for (y in 0 until height) {
                renderer.renderHlgSegment(rgb16, y, 0, width, width, neutralP3, strength, row)
                sink.onRow(y, row)
            }
            return
        }
        val renderers = Array(workers) { HncsRenderer(look) }
        val futures = arrayOfNulls<Future<*>>(workers)
        for (y in 0 until height) {
            for (wi in 0 until workers) {
                val x0 = width * wi / workers
                val x1 = width * (wi + 1) / workers
                val renderer = renderers[wi]
                futures[wi] = RenderPool.exec.submit(Callable {
                    renderer.renderHlgSegment(rgb16, y, x0, x1, width, neutralP3, strength, row)
                })
            }
            for (f in futures) f!!.get()
            sink.onRow(y, row)
        }
    }
}

internal data class X2dMatrixAnchor(val temp: Float, val values: DoubleArray)
internal data class X2dTableAnchor(val temp: Float, val values: FloatArray)

internal class X2dAsset(
    val gw: Int,
    val gh: Int,
    val cbStart: Float,
    val crStart: Float,
    val divFactor: Float,
    val matMax: Float,
    val tblMax: Float,
    val phocusCamToXyz: DoubleArray,
    val matrices: Array<X2dMatrixAnchor>,
    val tables: Array<X2dTableAnchor>,
    val reproTables: Array<X2dTableAnchor>,
    val hdrStd: FloatArray,
    val hdrOld: FloatArray,
    val hdrRep: FloatArray,
    val lightenGrad: FloatArray,
    val kStd: Float,
    val kOld: Float,
    val kRep: Float,
) {
    init {
        require(gw >= 2 && gh >= 2)
        require(divFactor.isFinite() && divFactor > 0f)
        require(matMax.isFinite() && tblMax.isFinite() && matMax > 0f && tblMax > 0f)
        require(kStd.isFinite() && kOld.isFinite() && kRep.isFinite())
        require(phocusCamToXyz.size == 9 && phocusCamToXyz.all { it.isFinite() })
        require(matrices.isNotEmpty() && tables.isNotEmpty() && reproTables.isNotEmpty())
        require(hdrStd.size == 65536 && hdrOld.size == 65536 && hdrRep.size == 65536)
        require(lightenGrad.size == 65536)
    }
}

internal object X2dAssetDecoder {
    private const val HEADER_SIZE = 60
    private const val CURVE_SIZE = 65536

    fun decode(bytes: ByteArray): X2dAsset {
        require(bytes.size >= 64) { "Truncated X2D HNCS asset" }
        require(bytes.copyOfRange(0, 8).contentEquals("X2DHNCS1".toByteArray(Charsets.US_ASCII))) {
            "Invalid X2D HNCS magic"
        }
        val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        header.position(8)
        val version = header.int
        val gw = header.int
        val gh = header.int
        val cbStart = header.float
        val crStart = header.float
        val divFactor = header.float
        val matMax = header.float
        val tblMax = header.float
        val kStd = header.float
        val kOld = header.float
        val kRep = header.float
        val rawLength = header.int
        val compressedLength = header.int
        require(header.position() == HEADER_SIZE)
        require(version == 1 && gw >= 2 && gh >= 2) { "Corrupt X2D asset header" }
        require(rawLength >= 0 && rawLength < Int.MAX_VALUE && compressedLength > 0)
        require(HEADER_SIZE.toLong() + compressedLength.toLong() == bytes.size.toLong()) {
            "Corrupt X2D compressed payload length"
        }
        val rawBytes = inflateExact(bytes, HEADER_SIZE, compressedLength, rawLength)
        val raw = ByteBuffer.wrap(rawBytes).order(ByteOrder.LITTLE_ENDIAN)

        val phocus = readDoubles(raw, 9)
        val matrixCount = readCount(raw)
        require(matrixCount.toLong() * 40L <= raw.remaining().toLong()) { "Truncated X2D matrices" }
        val matrices = Array(matrixCount) {
            val temp = raw.float
            X2dMatrixAnchor(temp, readDoubles(raw, 9))
        }
        validateAnchors(matrices.map { it.temp })

        val tableFloatsLong = gw.toLong() * gh.toLong() * 2L
        require(tableFloatsLong <= Int.MAX_VALUE) { "X2D table is too large" }
        val tableFloats = tableFloatsLong.toInt()
        val tableBytes = tableFloatsLong * 4L
        val tableCount = readCount(raw)
        require(tableCount.toLong() * (tableBytes + 4L) <= raw.remaining().toLong()) {
            "Truncated X2D colour tables"
        }
        val tables = Array(tableCount) {
            val temp = raw.float
            X2dTableAnchor(temp, readFloats(raw, tableFloats))
        }
        validateAnchors(tables.map { it.temp })

        val reproCount = readCount(raw)
        require(reproCount.toLong() * (tableBytes + 4L) <= raw.remaining().toLong()) {
            "Truncated X2D reproduction tables"
        }
        val reproTables = Array(reproCount) {
            val temp = raw.float
            X2dTableAnchor(temp, readFloats(raw, tableFloats))
        }
        validateAnchors(reproTables.map { it.temp })

        val filmStd = readNormalizedDoubles(raw, CURVE_SIZE)
        val filmOld = readNormalizedDoubles(raw, CURVE_SIZE)
        val filmRep = readNormalizedDoubles(raw, CURVE_SIZE)
        val lightenGrad = readNormalizedFloats(raw, CURVE_SIZE)
        require(!raw.hasRemaining()) { "Trailing bytes in X2D asset" }

        return X2dAsset(
            gw, gh, cbStart, crStart, divFactor, matMax, tblMax, phocus,
            matrices, tables, reproTables,
            buildHdrFilmcurve(filmStd, compandingGamma = false, isRepro = false),
            buildHdrFilmcurve(filmOld, compandingGamma = true, isRepro = false),
            buildHdrFilmcurve(filmRep, compandingGamma = false, isRepro = true),
            lightenGrad, kStd, kOld, kRep,
        )
    }

    private fun inflateExact(bytes: ByteArray, offset: Int, compressedLength: Int, rawLength: Int): ByteArray {
        val inflater = Inflater()
        try {
            inflater.setInput(bytes, offset, compressedLength)
            val output = ByteArray(rawLength + 1)
            var total = 0
            while (!inflater.finished()) {
                if (total == output.size) throw IllegalArgumentException("X2D payload exceeds declared length")
                val count = try {
                    inflater.inflate(output, total, output.size - total)
                } catch (e: DataFormatException) {
                    throw IllegalArgumentException("Corrupt X2D zlib payload", e)
                }
                if (count > 0) {
                    total += count
                } else if (inflater.needsInput() || inflater.needsDictionary()) {
                    throw IllegalArgumentException("Truncated X2D zlib payload")
                }
            }
            require(total == rawLength && inflater.remaining == 0) { "Corrupt X2D compressed payload" }
            return output.copyOf(rawLength)
        } finally {
            inflater.end()
        }
    }

    private fun readCount(buffer: ByteBuffer): Int {
        requireRemaining(buffer, 4)
        val count = buffer.int
        require(count >= 0) { "Negative X2D anchor count" }
        return count
    }

    private fun readDoubles(buffer: ByteBuffer, count: Int): DoubleArray {
        requireRemaining(buffer, count.toLong() * 4L)
        return DoubleArray(count) { buffer.float.toDouble() }
    }

    private fun readFloats(buffer: ByteBuffer, count: Int): FloatArray {
        requireRemaining(buffer, count.toLong() * 4L)
        return FloatArray(count) { buffer.float }
    }

    private fun readNormalizedDoubles(buffer: ByteBuffer, count: Int): DoubleArray {
        requireRemaining(buffer, count.toLong() * 2L)
        return DoubleArray(count) { (buffer.short.toInt() and 0xFFFF) / 65535.0 }
    }

    private fun readNormalizedFloats(buffer: ByteBuffer, count: Int): FloatArray {
        requireRemaining(buffer, count.toLong() * 2L)
        return FloatArray(count) { (buffer.short.toInt() and 0xFFFF) * INV_65535 }
    }

    private fun requireRemaining(buffer: ByteBuffer, count: Long) {
        require(count >= 0L && count <= buffer.remaining().toLong()) { "Truncated X2D asset payload" }
    }

    private fun validateAnchors(temps: List<Float>) {
        require(temps.isNotEmpty() && temps.all { it.isFinite() }) { "Invalid X2D anchors" }
        for (i in 1 until temps.size) require(temps[i] > temps[i - 1]) { "Unsorted X2D anchors" }
    }
}

private class PreparedLook(
    val asset: X2dAsset,
    val front: FloatArray,
    val post: FloatArray,
    val table: FloatArray,
    val hdrFilm: FloatArray,
    val gradation: FloatArray?,
    val gamma: Float,
    val contrast: Float,
    val satScale: Float,
    val useHighlightStrength: Boolean,
)

private fun prepareLook(
    asset: X2dAsset,
    neutralDisplay: FloatArray?,
    lookName: String,
    sceneCct: Float,
): PreparedLook {
    require(lookName in LOOKS) { "X2D look must be one of ${LOOKS.joinToString()}: $lookName" }
    val isRepro = lookName == "reproduction"
    val neutral = neutralDisplay ?: floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
    val neutral64 = DoubleArray(9) { neutral[it].toDouble() }
    val invPhocus = ColorMath.matInverse(asset.phocusCamToXyz)

    // Fallback for the undistributed Hasselblad 100-20-Coated6 Adobe Standard.dcp:
    // neutralDisplay (camera->linear sRGB) -> XYZ D65 -> Bradford D50 -> inverse Phocus
    // target-sensor calibration. Unlike upstream DualDcpBridge, this is not a complete
    // source/target ProPhoto D50 bridge: it has no target DCP ForwardMatrix/HueSatMap,
    // paired DCP white points, or per-file target baseline EV. sceneCct is only a scalar
    // Planckian white (no original Duv), so absolute upstream numerical parity is not claimed.
    val front = ColorMath.matMul(
        invPhocus,
        ColorMath.matMul(CAT_D65_TO_D50, ColorMath.matMul(SRGB_TO_XYZ, neutral64)),
    )
    for (i in front.indices) front[i] *= K_SCENE

    val whiteD65 = ColorMath.whiteXyzFromCctDuv(sceneCct.toDouble())
    val whiteD50 = ColorMath.matVec(CAT_D65_TO_D50, whiteD65)
    val nTarget = ColorMath.matVec(invPhocus, whiteD50)
    require(nTarget.all { it.isFinite() && it > 0.0 }) { "Invalid X2D target neutral from sceneCct" }
    val gain = DoubleArray(3) { 1.0 / nTarget[it] }
    val minGain = min(gain[0], min(gain[1], gain[2]))
    val nPhocus = DoubleArray(3) { minGain / gain[it] }
    val cctPhocus = xyzToTempRobertson(ColorMath.matVec(asset.phocusCamToXyz, nPhocus))

    // Upstream truncates the table CCT to an integer before interpolation, but retains
    // fractional CCT for matrix interpolation.
    val ttab = cctPhocus.coerceIn(2000.0, asset.tblMax.toDouble()).toInt().toFloat()
    val tmat = cctPhocus.coerceIn(2000.0, asset.matMax.toDouble())
    val table = interpolateTables(if (isRepro) asset.reproTables else asset.tables, ttab)
    val phocusMatrix = interpolateMatrices(asset.matrices, tmat)
    val kEng = when (lookName) {
        "old_standard" -> asset.kOld
        "reproduction" -> asset.kRep
        else -> asset.kStd
    }
    val scale = DoubleArray(3) { gain[it] * (GREY_SCENE / 0.18 * kEng.toDouble()) }
    val post = ColorMath.matMul(
        ColorMath.matMul(XYZ_D50_TO_HASS, phocusMatrix),
        ColorMath.matDiag(scale),
    )
    val front32 = front.toFloatArray()
    val post32 = post.toFloatArray()
    require(front32.all { it.isFinite() } && post32.all { it.isFinite() }) {
        "Non-finite X2D calibration matrix"
    }
    return PreparedLook(
        asset = asset,
        front = front32,
        post = post32,
        table = table,
        hdrFilm = when (lookName) {
            "old_standard" -> asset.hdrOld
            "reproduction" -> asset.hdrRep
            else -> asset.hdrStd
        },
        gradation = if (lookName == "lighten") asset.lightenGrad else null,
        gamma = if (lookName == "extra_contrast") 1.20f else 1.0f,
        contrast = if (lookName == "extra_contrast") 0.20f else 0.0f,
        satScale = if (lookName == "saturated") 1.10f else 1.0f,
        useHighlightStrength = !isRepro,
    )
}

private val LOOKS = arrayOf("standard", "saturated", "extra_contrast", "lighten", "old_standard", "reproduction")

private class HncsRenderer(private val look: PreparedLook) {
    private val raw = FloatArray(3)
    private val hass = FloatArray(3)
    private val mapped = FloatArray(3)
    private val perc = FloatArray(3)
    private val curved = FloatArray(3)
    private val hsl0 = FloatArray(3)
    private val hsl1 = FloatArray(3)
    private val p3 = FloatArray(3)
    private val temp = FloatArray(3)
    private val display = FloatArray(3)

    fun renderSdrSegment(
        rgb16: ShortArray,
        y: Int,
        x0: Int,
        x1: Int,
        width: Int,
        out: ShortArray,
    ) {
        var at = (y * width + x0) * 3
        var dst = x0 * 3
        for (x in x0 until x1) {
            renderP3(rgb16, at, p3)
            applySdrShoulder(p3)
            out[dst] = encodeSrgb16(display[0])
            out[dst + 1] = encodeSrgb16(display[1])
            out[dst + 2] = encodeSrgb16(display[2])
            at += 3
            dst += 3
        }
    }

    fun renderHlgSegment(
        rgb16: ShortArray,
        y: Int,
        x0: Int,
        x1: Int,
        width: Int,
        neutralP3: FloatArray,
        strength: Float,
        out: ShortArray,
    ) {
        var at = (y * width + x0) * 3
        var dst = x0 * 3
        for (x in x0 until x1) {
            renderP3(rgb16, at, p3)

            // Neutral side: adjusted camera RGB -> linear sRGB -> linear Display P3.
            val r = (rgb16[at].toInt() and 0xFFFF) * INV_65535
            val g = (rgb16[at + 1].toInt() and 0xFFFF) * INV_65535
            val b = (rgb16[at + 2].toInt() and 0xFFFF) * INV_65535
            val nr = neutralP3[0] * r + neutralP3[1] * g + neutralP3[2] * b
            val ng = neutralP3[3] * r + neutralP3[4] * g + neutralP3[5] * b
            val nb = neutralP3[6] * r + neutralP3[7] * g + neutralP3[8] * b

            // Both sides use the same Display P3 linear scale (SDR white ~= 1.0), so the
            // strength blend is applied before the shared HLG gamut/peak normalisation.
            val peak = HNCS_HDR_PEAK.toFloat()
            val sr = nr + (p3[0] - nr) * strength
            val sg = ng + (p3[1] - ng) * strength
            val sb = nb + (p3[2] - nb) * strength
            temp[0] = sr
            temp[1] = sg
            temp[2] = sb
            pullP3Gamut(temp, peak, mapped)
            out[dst] = encodeHlg16(hlgOetf(mapped[0] / peak))
            out[dst + 1] = encodeHlg16(hlgOetf(mapped[1] / peak))
            out[dst + 2] = encodeHlg16(hlgOetf(mapped[2] / peak))
            at += 3
            dst += 3
        }
    }

    /** Runs the HNCS chain up to the Display P3 HDR signal (before the SDR shoulder). */
    private fun renderP3(rgb16: ShortArray, at: Int, p3Out: FloatArray) {
        val r = (rgb16[at].toInt() and 0xFFFF) * INV_65535
        val g = (rgb16[at + 1].toInt() and 0xFFFF) * INV_65535
        val b = (rgb16[at + 2].toInt() and 0xFFFF) * INV_65535
        matVec(look.front, r, g, b, raw)
        for (c in 0..2) raw[c] = max(raw[c], 0.0f)
        matVec(look.post, raw[0], raw[1], raw[2], hass)
        colormap(hass, look.table, look.asset, mapped)

        val gain = HDR_MAX_GAIN.toFloat()
        val limit = HDR_RGB_LIMIT.toFloat()
        for (c in 0..2) {
            val hdrNorm = eval1d(look.hdrFilm, mapped[c] / gain)
            perc[c] = (fwdLstar(hdrNorm * gain) / limit).coerceIn(0.0f, 1.0f)
        }

        if (look.gradation != null || look.gamma != 1.0f || look.contrast != 0.0f) {
            for (c in 0..2) {
                val x = (perc[c] * limit).coerceIn(0.0f, limit)
                val y = if (look.gradation != null) {
                    if (x <= 1.0f) eval1d(look.gradation, x) else x
                } else {
                    val powered = max(x, 0.0f).pow(1.0f / look.gamma)
                    powered + 0.5f * look.contrast * contrastS6(powered)
                }
                curved[c] = (y / limit).coerceIn(0.0f, 1.0f)
            }
            rgbToHsl(perc, hsl0)
            rgbToHsl(curved, hsl1)
            hslToRgb(hsl0[0], hsl1[1], hsl1[2], perc)
        }
        if (look.satScale != 1.0f) {
            rgbToHsl(perc, hsl0)
            hslToRgb(hsl0[0], (hsl0[1] * look.satScale).coerceIn(0.0f, 1.0f), hsl0[2], perc)
        }
        for (c in 0..2) perc[c] = invLstar(perc[c] * limit) / gain
        if (look.useHighlightStrength) applyHighlightStrength(perc)
        matVec(HASS_TO_P3, perc[0] * gain, perc[1] * gain, perc[2] * gain, p3Out)
    }

    private fun applySdrShoulder(p3: FloatArray) {
        val y = luma(p3)
        val mn = min(p3[0], min(p3[1], p3[2]))
        val negativeScale = if (mn < 0.0f) y / max(y - mn, 1e-12f) else 1.0f
        val u = max(y - 0.35f, 0.0f)
        val radius = 0.65f
        val y2 = if (y <= 0.35f) max(y, 0.0f) else 0.35f + radius * (u / (u + radius))
        if (y > 0.0f) {
            val scale = y2 / max(y, 1e-12f)
            for (c in 0..2) temp[c] = (y + (p3[c] - y) * negativeScale) * scale
        } else {
            temp.fill(0.0f)
        }
        pullP3Gamut(temp, 1.0f, mapped)
        matVec(P3_TO_SRGB, mapped[0], mapped[1], mapped[2], display)
        for (c in 0..2) display[c] = display[c].coerceIn(0.0f, 1.0f)
    }

    private fun applyHighlightStrength(rgb: FloatArray) {
        // raw/hass are scratch here; the bridge values have already been consumed.
        for (c in 0..2) {
            val x = rgb[c].coerceIn(0.0f, 1.0f)
            raw[c] = x
            val resP = HS.pa * x * x + HS.pb * x + HS.pc
            // strength=50 gives sb=0.6125, so the upstream sb>0 branch is always used.
            val resHi = HS.pha * x * x + HS.phb * x + HS.phc
            hass[c] = when {
                x < HS.x1 -> x
                x < HS.x2 -> resP
                else -> resHi
            }.coerceIn(0.0f, 1.0f)
        }
        rgbToHsl(raw, hsl0)
        rgbToHsl(hass, hsl1)
        val sb = 0.6125f
        val asf = 1.0f - sb
        val satB = 0.5f
        val a = hsl1[1] - hsl0[1]
        val b = hsl0[1] - 0.5f * a * asf
        val saturation = (a * satB + b).coerceIn(0.0f, 1.0f)
        val lightness = (1.0f - sb) * hsl0[2] + sb * hsl1[2]
        hslToRgb(hsl0[0], saturation, lightness, rgb)
    }
}

private fun hlgOetf(e: Float): Float {
    val x = max(e, 0.0f)
    return if (x <= 1f / 12f) {
        sqrt(3.0f * x)
    } else {
        HLG_A.toFloat() * ln((12.0f * x - HLG_B.toFloat()).coerceAtLeast(1e-12f)) + HLG_C.toFloat()
    }
}

private fun buildHdrFilmcurve(film: DoubleArray, compandingGamma: Boolean, isRepro: Boolean): FloatArray {
    if (isRepro) return FloatArray(65536) { it / 65535.0f }
    val base = DoubleArray(65536) { i ->
        if (compandingGamma) film[i].pow(GAMMA_HASS) else invLstar(film[i])
    }
    val n = 65535.0
    val xStop = n / sqrt(2.0)
    val curve = DoubleArray(65536)
    var joinI = 0
    var mJoin = 1.0
    var bJoin = 0.0
    for (i in 0 until 65536) {
        val pos = i * HDR_MAX_GAIN
        if (pos >= 65535.0) break
        val lo = pos.toInt()
        val hi = min(lo + 1, 65535)
        val f = pos - lo
        curve[i] = base[lo] * (1.0 - f) + base[hi] * f
        joinI = i
        if (pos >= 20000.0 && lo >= 20) {
            val r8 = lo - 20
            val m = (base[lo] - base[r8]) / 20.0
            val b = base[r8] - m * r8
            if (m * xStop + b < 1.0) {
                mJoin = m
                bJoin = b
                break
            }
        }
    }
    for (i in joinI + 1 until 65536) curve[i] = mJoin * (i * HDR_MAX_GAIN) + bJoin
    val x1 = max(10, joinI)
    val y1 = curve[x1]
    val m1 = (curve[x1 + 10] - curve[x1 - 10]) / 20.0
    val x2 = n / HDR_MAX_GAIN
    if (x2 > x1 + 2) {
        val dx = x2 - x1
        val yt = sqrt(2.0)
        val a = (yt - y1 - m1 * dx) / (dx * dx)
        val b = m1 - 2.0 * a * x1
        val c = y1 - a * x1 * x1 - b * x1
        val mEnd = 2.0 * a * x2 + b
        for (i in x1 until 65536) {
            curve[i] = if (i <= x2) a * i * i + b * i + c else yt + mEnd * (i - x2)
        }
    }
    return FloatArray(65536) { (curve[it] / HDR_MAX_GAIN).toFloat() }
}

private fun interpolateMatrices(anchors: Array<X2dMatrixAnchor>, t: Double): DoubleArray {
    if (t <= anchors[0].temp) return anchors[0].values
    if (t >= anchors.last().temp) return anchors.last().values
    for (i in 0 until anchors.lastIndex) {
        val a = anchors[i]
        val b = anchors[i + 1]
        if (t >= a.temp && t <= b.temp) {
            val w = (t - a.temp) / (b.temp - a.temp)
            return ColorMath.mix(a.values, b.values, w)
        }
    }
    return anchors.last().values
}

private fun interpolateTables(anchors: Array<X2dTableAnchor>, t: Float): FloatArray {
    if (t <= anchors[0].temp) return anchors[0].values
    if (t >= anchors.last().temp) return anchors.last().values
    for (i in 0 until anchors.lastIndex) {
        val a = anchors[i]
        val b = anchors[i + 1]
        if (t >= a.temp && t <= b.temp) {
            val w = (t - a.temp) / (b.temp - a.temp)
            return FloatArray(a.values.size) { j -> a.values[j] * (1.0f - w) + b.values[j] * w }
        }
    }
    return anchors.last().values
}

private fun xyzToTempRobertson(xyz: DoubleArray): Double {
    val denominator = xyz[0] + 15.0 * xyz[1] + 3.0 * xyz[2]
    if (!denominator.isFinite() || abs(denominator) <= 1e-20) return 5500.0
    val u = 4.0 * xyz[0] / denominator
    val v = 6.0 * xyz[1] / denominator
    val distances = DoubleArray(31) { i ->
        val at = i * 4
        val slope = ROB_TABLE[at + 3]
        (-(u - ROB_TABLE[at + 1]) * slope + (v - ROB_TABLE[at + 2])) / hypot(1.0, slope)
    }
    for (i in 0 until 30) {
        if (distances[i] * distances[i + 1] <= 0.0) {
            val f = abs(distances[i]) / (abs(distances[i]) + abs(distances[i + 1]) + 1e-18)
            val mired = ROB_TABLE[i * 4] * (1.0 - f) + ROB_TABLE[(i + 1) * 4] * f
            return if (mired > 1e-9) 1e6 / mired else 50000.0
        }
    }
    return 5500.0
}

private fun colormap(input: FloatArray, table: FloatArray, asset: X2dAsset, out: FloatArray) {
    val r = input[0].coerceIn(0.0f, HDR_MAX_GAIN.toFloat())
    val g = input[1].coerceIn(0.0f, HDR_MAX_GAIN.toFloat())
    val b = input[2].coerceIn(0.0f, HDR_MAX_GAIN.toFloat())
    val y = RGB_TO_YCC[0] * r + RGB_TO_YCC[1] * g + RGB_TO_YCC[2] * b
    val cb = RGB_TO_YCC[3] * r + RGB_TO_YCC[4] * g + RGB_TO_YCC[5] * b
    val cr = RGB_TO_YCC[6] * r + RGB_TO_YCC[7] * g + RGB_TO_YCC[8] * b
    val ok = y > 1e-6f
    val safeY = if (ok) y else 1.0f
    val px = (asset.divFactor * cb / safeY - asset.cbStart).coerceIn(0.0f, (asset.gw - 1).toFloat())
    val py = (asset.divFactor * cr / safeY - asset.crStart).coerceIn(0.0f, (asset.gh - 1).toFloat())
    val x0 = floor(px).toInt().coerceIn(0, asset.gw - 2)
    val y0 = floor(py).toInt().coerceIn(0, asset.gh - 2)
    val fx = px - x0
    val fy = py - y0
    val i00 = (y0 * asset.gw + x0) * 2
    val i01 = i00 + 2
    val i10 = i00 + asset.gw * 2
    val i11 = i10 + 2
    val mapped0 = (table[i00] * (1.0f - fx) + table[i01] * fx) * (1.0f - fy) +
        (table[i10] * (1.0f - fx) + table[i11] * fx) * fy
    val mapped1 = (table[i00 + 1] * (1.0f - fx) + table[i01 + 1] * fx) * (1.0f - fy) +
        (table[i10 + 1] * (1.0f - fx) + table[i11 + 1] * fx) * fy

    val mean = (r + g + b) / 3.0f
    val saturation = if (mean > 1e-12f) {
        max(abs(r - mean), max(abs(g - mean), abs(b - mean))) / max(mean, 1e-12f)
    } else {
        0.0f
    }
    val grayWeight = if (saturation < CC_GRAY_HIGH) {
        (saturation - CC_GRAY_LOW) / (CC_GRAY_HIGH - CC_GRAY_LOW)
    } else {
        1.0f
    }
    val tDark = max(1.0f - y / CC_DARK_LUMA_LIMIT, 0.0f)
    val darkWeight = 1.0f - CC_DARK_DROP * tDark * tDark
    val weight = max(min(grayWeight, darkWeight), 0.0f)
    val chromaScale = y * weight / asset.divFactor
    val ycc1 = mapped0 * chromaScale
    val ycc2 = mapped1 * chromaScale
    if (ok) {
        out[0] = (YCC_TO_RGB[0] * y + YCC_TO_RGB[1] * ycc1 + YCC_TO_RGB[2] * ycc2)
            .coerceIn(0.0f, HDR_MAX_GAIN.toFloat())
        out[1] = (YCC_TO_RGB[3] * y + YCC_TO_RGB[4] * ycc1 + YCC_TO_RGB[5] * ycc2)
            .coerceIn(0.0f, HDR_MAX_GAIN.toFloat())
        out[2] = (YCC_TO_RGB[6] * y + YCC_TO_RGB[7] * ycc1 + YCC_TO_RGB[8] * ycc2)
            .coerceIn(0.0f, HDR_MAX_GAIN.toFloat())
    } else {
        out[0] = r
        out[1] = g
        out[2] = b
    }
}

private fun pullP3Gamut(input: FloatArray, maxValue: Float, out: FloatArray) {
    val y = luma(input)
    val mn = min(input[0], min(input[1], input[2]))
    val negativeScale = if (mn < 0.0f) y / max(y - mn, 1e-12f) else 1.0f
    val r0 = y + (input[0] - y) * negativeScale
    val g0 = y + (input[1] - y) * negativeScale
    val b0 = y + (input[2] - y) * negativeScale
    val mx = max(r0, max(g0, b0))
    val highScale = if (mx > maxValue) {
        max(maxValue - y, 0.0f) / max(mx - y, 1e-12f)
    } else {
        1.0f
    }
    val r1 = y + (r0 - y) * highScale
    val g1 = y + (g0 - y) * highScale
    val b1 = y + (b0 - y) * highScale
    when {
        y <= 0.0f -> out.fill(0.0f)
        y >= maxValue -> out.fill(maxValue)
        else -> {
            out[0] = r1.coerceIn(0.0f, maxValue)
            out[1] = g1.coerceIn(0.0f, maxValue)
            out[2] = b1.coerceIn(0.0f, maxValue)
        }
    }
}

private fun luma(rgb: FloatArray): Float = P3_LUMA[0] * rgb[0] + P3_LUMA[1] * rgb[1] + P3_LUMA[2] * rgb[2]

private fun eval1d(table: FloatArray, x: Float): Float {
    val p = x.coerceIn(0.0f, 1.0f) * (table.size - 1)
    val i0 = floor(p).toInt().coerceIn(0, table.size - 2)
    val f = p - i0
    return table[i0] * (1.0f - f) + table[i0 + 1] * f
}

private fun fwdLstar(x: Float): Float = if (x <= (216.0f / 24389.0f)) {
    x * (24389.0f / 2700.0f)
} else {
    1.16f * max(x, 1e-12f).pow(1.0f / 3.0f) - 0.16f
}

private fun invLstar(t: Float): Float = if (t <= 0.08f) {
    t * (2700.0f / 24389.0f)
} else {
    val v = (t + 0.16f) / 1.16f
    v * v * v
}

private fun invLstar(t: Double): Double = if (t <= 0.08) {
    t * (2700.0 / 24389.0)
} else {
    val v = (t + 0.16) / 1.16
    v * v * v
}

private fun rgbToHsl(rgb: FloatArray, out: FloatArray) {
    val r = rgb[0]
    val g = rgb[1]
    val b = rgb[2]
    val mn = min(r, min(g, b))
    val mx = max(r, max(g, b))
    val l = 0.5f * (mx + mn)
    val d = mx - mn
    val achromatic = d <= 1e-12f || l <= 1e-12f || l >= 1.0f - 1e-12f
    val sd = if (achromatic) 1.0f else d
    val sl = if (achromatic) 0.5f else l
    val rawS = if (sl <= 0.5f) 0.5f * sd / sl else 0.5f * sd / max(1.0f - sl, 1e-12f)
    val s = if (achromatic) 0.0f else rawS.coerceIn(0.0f, 1.0f)
    val h = when {
        achromatic -> 0.0f
        mx == r -> 60.0f * positiveMod((g - b) / sd, 6.0f)
        mx == g -> 60.0f * ((b - r) / sd + 2.0f)
        else -> 60.0f * ((r - g) / sd + 4.0f)
    }
    out[0] = positiveMod(h, 360.0f)
    out[1] = s
    out[2] = l
}

private fun hslToRgb(h: Float, s: Float, l: Float, out: FloatArray) {
    if (s <= 1e-12f) {
        out.fill(l)
        return
    }
    val q = if (l <= 0.5f) l * (1.0f + s) else l + s - l * s
    val p = 2.0f * l - q
    val hk = positiveMod(h / 360.0f, 1.0f)
    out[0] = hslChannel(p, q, hk + 1.0f / 3.0f)
    out[1] = hslChannel(p, q, hk)
    out[2] = hslChannel(p, q, hk - 1.0f / 3.0f)
}

private fun hslChannel(p: Float, q: Float, t: Float): Float {
    val u = positiveMod(t, 1.0f)
    return when {
        u < 1.0f / 6.0f -> p + (q - p) * 6.0f * u
        u < 0.5f -> q
        u < 2.0f / 3.0f -> p + (q - p) * 6.0f * (2.0f / 3.0f - u)
        else -> p
    }
}

private fun positiveMod(value: Float, modulus: Float): Float {
    val rem = value % modulus
    return if (rem < 0.0f) rem + modulus else rem
}

private fun contrastS6(x: Float): Float = when {
    x < 0.5f -> 2.0f * x * x - x
    x < 0.9267767f -> 3.0f * x - 2.0f * x * x - 1.0f
    x < 1.103553f -> 2.0f * x * x - (3.0f + sqrt(2.0f)) * x + 2.43566f
    else -> 0.0f
}

private fun matVec(m: FloatArray, r: Float, g: Float, b: Float, out: FloatArray) {
    val x = m[0] * r + m[1] * g + m[2] * b
    val y = m[3] * r + m[4] * g + m[5] * b
    val z = m[6] * r + m[7] * g + m[8] * b
    out[0] = x
    out[1] = y
    out[2] = z
}

private fun encodeSrgb16(linear: Float): Short {
    val index = (linear.coerceIn(0.0f, 1.0f) * 65535.0f).toInt()
    return (ColorEngine.srgbEncodeTable[index] * 65535.0f).roundToInt().toShort()
}

private fun encodeHlg16(encoded: Float): Short =
    (encoded.coerceIn(0.0f, 1.0f) * 65535.0f).roundToInt().toShort()

private fun DoubleArray.toFloatArray(): FloatArray = FloatArray(size) { this[it].toFloat() }
