package com.anycam.mobile.dcp

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Adobe DCP (DNG Camera Profile) parsed from a TIFF container, plus the dual-illuminant
 * colour-math entry points used by the dual-DCP bridge.
 *
 * Faithful port of `anycam/core/dcp.py:DcpProfile` (without the Adobe-Standard directory search,
 * which is desktop-only). Matrices are row-major `FloatArray(9)`; internal interpolation and the
 * `to_scene_params` / `from_scene_params` linear algebra run in [Double] (see [ColorMath]).
 *
 * @param hsm  HueSatMap at the first calibration illuminant (table #1).
 * @param hsm2 HueSatMap at the second calibration illuminant (table #2), or `hsm`/`null` when
 *             the profile only carries one table. The two are blended by CCT in [atCct].
 */
data class DcpProfile(
    val make: String?,
    val model: String?,
    val colorMatrix1: FloatArray?,
    val colorMatrix2: FloatArray?,
    val forwardMatrix1: FloatArray?,
    val forwardMatrix2: FloatArray?,
    val calibrationIlluminant1: Int?,
    val calibrationIlluminant2: Int?,
    val hsm: HueSatMap?,
    val hsm2: HueSatMap? = null,
) {
    /** CCT (Kelvin) of the first calibration illuminant; defaults to Standard A (2856 K). */
    val t1: Double get() = calibrationIlluminant1?.let { ColorMath.ILLUM_T[it] } ?: 2856.0
    /** CCT (Kelvin) of the second calibration illuminant; defaults to D65 (6504 K). */
    val t2: Double get() = calibrationIlluminant2?.let { ColorMath.ILLUM_T[it] } ?: 6504.0

    /** DNG-spec interpolation weight: clip((1/cct - 1/t1)/(1/t2 - 1/t1), 0, 1). */
    fun weight(cct: Double): Double {
        if (kotlin.math.abs(t2 - t1) < 1e-6) return 0.5
        return ((1.0 / cct - 1.0 / t1) / (1.0 / t2 - 1.0 / t1)).coerceIn(0.0, 1.0)
    }

    /**
     * Interpolated (ColorMatrix, ForwardMatrix?, HueSatMap?) at [cct]. The two illuminant sets are
     * blended linearly by [weight], matching `DcpProfile.at`.
     */
    fun atCct(cct: Double): Triple<DoubleArray, DoubleArray?, HueSatMap?> {
        val w = weight(cct)
        val cm2 = colorMatrix2 ?: colorMatrix1!!
        val cm = ColorMath.mix(colorMatrix1!!, cm2, w)
        val fm = if (forwardMatrix1 != null) {
            ColorMath.mix(forwardMatrix1, forwardMatrix2 ?: forwardMatrix1, w)
        } else null
        val hsmBlend = when {
            hsm == null -> null
            hsm2 == null || hsm2 === hsm -> hsm
            else -> hsm.blend(hsm2, w)
        }
        return Triple(cm, fm, hsmBlend)
    }

    /** Camera neutral `n = CM(cct) * xyz`, normalised to G=1; returns (n, cct). */
    fun neutralOfWhite(xyz: DoubleArray): Pair<DoubleArray, Double> {
        val cct = ColorMath.cctAndDuv(xyz).first
        val cm = atCct(cct).first
        val n = ColorMath.matVec(cm, xyz)
        n[0] /= n[1]; n[2] /= n[1]; n[1] = 1.0
        return n to cct
    }

    /**
     * Recover the scene-white XYZ (Y=1) from a camera-space neutral, matching
     * `DcpProfile.white_of_neutral` (30-iteration fixed point on the CM).
     */
    fun whiteOfNeutral(n: DoubleArray): Pair<DoubleArray, Double> {
        var cct = 5000.0
        var xyz = ColorMath.XYZ_D65.copyOf()
        var i = 0
        while (i < 30) {
            val cm = atCct(cct).first
            xyz = ColorMath.matVec(ColorMath.matInverse(cm), n)
            val yg = xyz[1]
            xyz = doubleArrayOf(xyz[0] / yg, 1.0, xyz[2] / yg)
            val newCct = ColorMath.cctAndDuv(xyz).first
            if (kotlin.math.abs(1.0 / newCct - 1.0 / cct) < 1e-9) { cct = newCct; break }
            cct = newCct
            i++
        }
        return xyz to cct
    }

    /**
     * Scene-side params under [whiteXyz]: `(cam -> ProPhoto D50 matrix, HueSatMap?, hsmSrgb)`.
     * ForwardMatrix is preferred; otherwise ColorMatrix is inverted and linearised with a
     * Bradford CAT (white -> D50), exactly as `DcpProfile.to_scene_params`.
     */
    fun toSceneParams(whiteXyz: DoubleArray): Triple<DoubleArray, HueSatMap?, Boolean> {
        val (n, cct) = neutralOfWhite(whiteXyz)
        val (cm, fm, hsm) = atCct(cct)
        val m = if (fm != null) {
            val diagInvN = ColorMath.matDiag(doubleArrayOf(1.0 / n[0], 1.0 / n[1], 1.0 / n[2]))
            ColorMath.matMul(ColorMath.XYZ_TO_PROPHOTO, ColorMath.matMul(fm, diagInvN))
        } else {
            val invCm = ColorMath.matInverse(cm)
            val s = 1.0 / ColorMath.matVec(invCm, n)[1]
            val sInvCm = DoubleArray(9) { invCm[it] * s }
            val cat = ColorMath.catBradford(whiteXyz, ColorMath.XYZ_D50)
            ColorMath.matMul(ColorMath.XYZ_TO_PROPHOTO, ColorMath.matMul(cat, sInvCm))
        }
        return Triple(m, hsm, hsm?.srgbEncoded == true)
    }

    /**
     * Inverse scene-side params under [whiteXyz]: `(ProPhoto D50 -> cam matrix, HueSatMap?, hsmSrgb)`,
     * matching `DcpProfile.from_scene_params`.
     */
    fun fromSceneParams(whiteXyz: DoubleArray): Triple<DoubleArray, HueSatMap?, Boolean> {
        val (n, cct) = neutralOfWhite(whiteXyz)
        val (cm, fm, hsm) = atCct(cct)
        val m = if (fm != null) {
            val diagN = ColorMath.matDiag(n)
            ColorMath.matMul(diagN, ColorMath.matMul(ColorMath.matInverse(fm), ColorMath.PROPHOTO_TO_XYZ))
        } else {
            val invCm = ColorMath.matInverse(cm)
            val s = 1.0 / ColorMath.matVec(invCm, n)[1]
            val sInvCm = DoubleArray(9) { invCm[it] * s }
            val cat = ColorMath.catBradford(whiteXyz, ColorMath.XYZ_D50)
            val camToPp = ColorMath.matMul(ColorMath.XYZ_TO_PROPHOTO, ColorMath.matMul(cat, sInvCm))
            ColorMath.matInverse(camToPp)
        }
        return Triple(m, hsm, hsm?.srgbEncoded == true)
    }

    companion object {
        // DNG / DCP tag numbers (verified against dcp.py and the DNG specification).
        private const val TAG_MAKE = 271
        private const val TAG_MODEL = 272
        private const val TAG_UNIQUE_CAMERA_MODEL = 50708
        private const val TAG_COLOR_MATRIX_1 = 50721
        private const val TAG_COLOR_MATRIX_2 = 50722
        private const val TAG_CALIBRATION_ILLUMINANT_1 = 50778
        private const val TAG_CALIBRATION_ILLUMINANT_2 = 50779
        private const val TAG_PROFILE_HUE_SAT_MAP_DIMS = 50937
        private const val TAG_PROFILE_HUE_SAT_MAP_DATA_1 = 50938
        private const val TAG_PROFILE_HUE_SAT_MAP_DATA_2 = 50939
        private const val TAG_FORWARD_MATRIX_1 = 50964
        private const val TAG_FORWARD_MATRIX_2 = 50965
        private const val TAG_PROFILE_HUE_SAT_MAP_ENCODING = 51107

        // TIFF type sizes (index = type code).
        private val TYPE_SIZES = intArrayOf(0, 1, 1, 2, 4, 8, 1, 1, 2, 4, 8, 4, 8)

        /**
         * Parse an Adobe `.dcp` (TIFF container, either byte order) with a minimal IFD0 reader.
         * Throws [IllegalArgumentException] on truncated / non-TIFF input or an unsupported 3-D
         * HueSatMap (V divisions != 1), matching `dcp.py`.
         */
        fun readDcp(bytes: ByteArray): DcpProfile {
            require(bytes.size >= 8) { "DCP file too small (${bytes.size} bytes)" }
            // Faithful to dcp.py: only the byte-order mark drives endianness ("II" -> little,
            // anything else -> big). The magic field at offset 2 is NOT validated — real Adobe
            // DCPs in the wild (e.g. the bundled OPPO profiles) carry a non-standard value there.
            val order = if (bytes[0] == 'I'.code.toByte() && bytes[1] == 'I'.code.toByte())
                ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
            val bb = ByteBuffer.wrap(bytes).order(order)
            bb.position(4) // IFD0 offset lives at bytes 4..7 (mirrors dcp.py's b[4:8])
            val ifdOff = bb.int
            require(ifdOff in 0 until bytes.size - 1) { "Bad IFD0 offset $ifdOff" }
            bb.position(ifdOff)
            val n = bb.short.toInt() and 0xFFFF

            data class Entry(val type: Int, val count: Int, val valueOffset: Int)
            val tags = HashMap<Int, Entry>(n * 2)
            for (i in 0 until n) {
                val pos = ifdOff + 2 + i * 12
                if (pos + 12 > bytes.size) break
                bb.position(pos)
                val tag = bb.short.toInt() and 0xFFFF
                val type = bb.short.toInt() and 0xFFFF
                val count = bb.int
                val valueOrOffset = bb.int
                val typeSize = TYPE_SIZES.getOrElse(type) { 0 }
                if (typeSize == 0) continue
                val byteLen = count * typeSize
                val valueOffset = if (byteLen <= 4) pos + 8 else valueOrOffset
                if (valueOffset < 0 || valueOffset + byteLen > bytes.size) continue
                tags[tag] = Entry(type, count, valueOffset)
            }

            fun readAscii(tag: Int): String? {
                val e = tags[tag] ?: return null
                val arr = ByteArray(e.count)
                bb.position(e.valueOffset); bb.get(arr)
                val end = arr.indexOfFirst { it == 0.toByte() }.let { if (it < 0) arr.size else it }
                return String(arr, 0, end, Charsets.US_ASCII)
            }
            fun readShort(tag: Int): Int? {
                val e = tags[tag] ?: return null
                bb.position(e.valueOffset)
                return bb.short.toInt() and 0xFFFF
            }
            fun readFirstLong(tag: Int): Int? {
                val e = tags[tag] ?: return null
                if (e.count < 1) return null
                bb.position(e.valueOffset)
                return bb.int
            }
            fun readLongs(tag: Int): IntArray? {
                val e = tags[tag] ?: return null
                bb.position(e.valueOffset)
                return IntArray(e.count) { bb.int }
            }
            fun readSrational9(tag: Int): FloatArray? {
                val e = tags[tag] ?: return null
                if (e.type != 10 && e.type != 5) return null
                bb.position(e.valueOffset)
                val out = FloatArray(9)
                for (i in 0 until 9) {
                    val num = bb.int
                    val den = bb.int
                    out[i] = if (den != 0) num.toFloat() / den else 0f
                }
                return out
            }
            fun readFloats(tag: Int, expected: Int): FloatArray? {
                val e = tags[tag] ?: return null
                if (e.type != 11 || e.count != expected) return null
                bb.position(e.valueOffset)
                val out = FloatArray(e.count)
                for (i in 0 until e.count) out[i] = bb.float
                return out
            }

            val cm1 = readSrational9(TAG_COLOR_MATRIX_1)
                ?: throw IllegalArgumentException("DCP missing ColorMatrix1 (tag $TAG_COLOR_MATRIX_1)")
            val cm2 = readSrational9(TAG_COLOR_MATRIX_2) ?: cm1
            val fm1 = readSrational9(TAG_FORWARD_MATRIX_1)
            val fm2 = readSrational9(TAG_FORWARD_MATRIX_2) ?: fm1
            val illum1 = readShort(TAG_CALIBRATION_ILLUMINANT_1)
            val illum2 = readShort(TAG_CALIBRATION_ILLUMINANT_2)
            val unique = readAscii(TAG_UNIQUE_CAMERA_MODEL)
            val make = readAscii(TAG_MAKE) ?: unique?.substringBefore(' ')?.takeIf { it.isNotBlank() }
            val model = readAscii(TAG_MODEL) ?: unique

            val srgbEncoded = (readShort(TAG_PROFILE_HUE_SAT_MAP_ENCODING)
                ?: readFirstLong(TAG_PROFILE_HUE_SAT_MAP_ENCODING) ?: 0) == 1

            val dims = readLongs(TAG_PROFILE_HUE_SAT_MAP_DIMS)
            var hsm1: HueSatMap? = null
            var hsm2: HueSatMap? = null
            if (dims != null && dims.size >= 3) {
                val hd = dims[0]; val sd = dims[1]; val vd = dims[2]
                if (vd != 1) {
                    throw IllegalArgumentException("3-D HueSatMap (V divisions=$vd) is not supported by the dual-DCP bridge")
                }
                val count = hd * sd * 3
                val data1 = readFloats(TAG_PROFILE_HUE_SAT_MAP_DATA_1, count)
                if (data1 != null) {
                    hsm1 = HueSatMap(data1, hd, sd, srgbEncoded)
                    val data2 = readFloats(TAG_PROFILE_HUE_SAT_MAP_DATA_2, count)
                    hsm2 = if (data2 != null) HueSatMap(data2, hd, sd, srgbEncoded) else hsm1
                }
            }

            return DcpProfile(make, model, cm1, cm2, fm1, fm2, illum1, illum2, hsm1, hsm2)
        }

        /**
         * Build a source-side profile from DNG metadata (no HueSatMap). Returns `null` when no
         * ColorMatrix1 is available — the bridge cannot operate without at least one colour matrix.
         */
        fun fromDngTags(
            make: String?, model: String?,
            cm1: FloatArray?, cm2: FloatArray?,
            fm1: FloatArray?, fm2: FloatArray?,
            illum1: Int?, illum2: Int?,
        ): DcpProfile? {
            if (cm1 == null) return null
            return DcpProfile(make, model, cm1, cm2 ?: cm1, fm1, fm2 ?: fm1, illum1, illum2, null, null)
        }
    }
}
