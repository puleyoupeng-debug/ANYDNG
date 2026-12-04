package com.anycam.studio.raw

import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * TIFF-structured metadata extracted from a DNG file.
 *
 * All matrices are row-major 3x3 in FloatArray(9).
 * - colorMatrix1/2:    XYZ -> cam_rgb (DNG tag 50721/50722)
 * - forwardMatrix1/2:  cam_rgb -> XYZ (DNG tag 50964/50965)
 * - asShotNeutral:     per-channel WB neutral (DNG tag 50728)
 */
data class DngMetadata(
    val width: Int,
    val height: Int,
    val orientation: Int,
    val make: String?,
    val model: String?,
    val colorMatrix1: FloatArray?,
    val colorMatrix2: FloatArray?,
    val forwardMatrix1: FloatArray?,
    val forwardMatrix2: FloatArray?,
    val asShotNeutral: FloatArray?,
    val calibrationIlluminant1: Int?,
    val calibrationIlluminant2: Int?,
    // EXIF-like tags — default null so older construction sites still compile
    val lensMake: String? = null,
    val lensModel: String? = null,
    val focalLength: Float? = null,
    val focalLength35mm: Float? = null,
    val exposureTime: Float? = null,
    val fNumber: Float? = null,
    val iso: Int? = null,
    val gpsLat: Double? = null,
    val gpsLon: Double? = null,
)

/**
 * Streaming TIFF/DNG metadata reader. Uses a memory-mapped file so we never
 * load an 80MB DNG into the Java heap — only the few tag bytes we actually need.
 *
 * Supports:
 *   - Little-endian ("II") and big-endian ("MM") TIFF
 *   - IFD0 + chained IFDs + SubIFDs (DNG uses SubIFD for the raw IFD)
 *   - Inline values (count*size <= 4) and offset values
 *   - RATIONAL / SRATIONAL types
 *   - Bounds-checked reads
 */
class DngMetadataReader(file: File) : Closeable {

    private val channel = FileChannel.open(file.toPath(), java.nio.file.StandardOpenOption.READ)
    private val buf: MappedByteBuffer = channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size())
    private lateinit var order: ByteOrder

    private val TAG_IMAGE_WIDTH = 256
    private val TAG_IMAGE_LENGTH = 257
    private val TAG_MAKE = 271
    private val TAG_MODEL = 272
    private val TAG_ORIENTATION = 274
    private val TAG_SUB_IFD = 330
    private val TAG_EXIF_IFD = 34665
    private val TAG_COLOR_MATRIX_1 = 50721
    private val TAG_COLOR_MATRIX_2 = 50722
    private val TAG_AS_SHOT_NEUTRAL = 50728
    private val TAG_CALIB_ILLUM_1 = 50778
    private val TAG_CALIB_ILLUM_2 = 50779
    private val TAG_LENS_MAKE = 42035
    private val TAG_LENS_MODEL = 42036
    private val TAG_FOCAL_LENGTH = 37386
    private val TAG_FOCAL_LENGTH_35MM = 41989
    private val TAG_EXPOSURE_TIME = 33434
    private val TAG_F_NUMBER = 33437
    private val TAG_ISO_SPEED = 34855
    private val TAG_FORWARD_MATRIX_1 = 50964
    private val TAG_FORWARD_MATRIX_2 = 50965

    private val TYPE_SIZES = intArrayOf(
        0,  // 0 unused
        1,  // 1 BYTE
        1,  // 2 ASCII
        2,  // 3 SHORT
        4,  // 4 LONG
        8,  // 5 RATIONAL
        1,  // 6 SBYTE
        1,  // 7 UNDEFINED
        2,  // 8 SSHORT
        4,  // 9 SLONG
        8,  // 10 SRATIONAL
        4,  // 11 FLOAT
        8,  // 12 DOUBLE
    )

    fun read(): DngMetadata {
        // --- TIFF header ---
        buf.rewind()
        val byteOrderMark = buf.short.toInt() and 0xFFFF
        order = when (byteOrderMark) {
            0x4949 -> ByteOrder.LITTLE_ENDIAN   // "II"
            0x4D4D -> ByteOrder.BIG_ENDIAN      // "MM"
            else -> throw IllegalArgumentException("Not a TIFF file (bad byte order mark: 0x${byteOrderMark.toString(16)})")
        }
        buf.order(order)
        val magic = buf.short.toInt() and 0xFFFF
        if (magic != 42) throw IllegalArgumentException("Not a TIFF file (magic=$magic)")
        val ifd0Offset = buf.int

        // --- Walk all IFDs, collecting tags ---
        val tags = mutableMapOf<Int, TiffEntry>()
        val visited = mutableSetOf<Int>()
        var ifdOffset = ifd0Offset
        while (ifdOffset != 0 && ifdOffset !in visited) {
            visited += ifdOffset
            ifdOffset = readIfd(ifdOffset, tags, visited)
        }

        // --- Extract the tags we care about ---
        return DngMetadata(
            width = tags[TAG_IMAGE_WIDTH]?.readIntAt(0) ?: 0,
            height = tags[TAG_IMAGE_LENGTH]?.readIntAt(0) ?: 0,
            orientation = tags[TAG_ORIENTATION]?.readIntAt(0) ?: 1,
            make = tags[TAG_MAKE]?.readAscii(),
            model = tags[TAG_MODEL]?.readAscii(),
            colorMatrix1 = tags[TAG_COLOR_MATRIX_1]?.readSrationalMatrix9(),
            colorMatrix2 = tags[TAG_COLOR_MATRIX_2]?.readSrationalMatrix9(),
            forwardMatrix1 = tags[TAG_FORWARD_MATRIX_1]?.readSrationalMatrix9(),
            forwardMatrix2 = tags[TAG_FORWARD_MATRIX_2]?.readSrationalMatrix9(),
            asShotNeutral = tags[TAG_AS_SHOT_NEUTRAL]?.readRationalArray3(),
            calibrationIlluminant1 = tags[TAG_CALIB_ILLUM_1]?.readIntAt(0),
            calibrationIlluminant2 = tags[TAG_CALIB_ILLUM_2]?.readIntAt(0),
            lensMake = tags[TAG_LENS_MAKE]?.readAscii(),
            lensModel = tags[TAG_LENS_MODEL]?.readAscii(),
            focalLength = tags[TAG_FOCAL_LENGTH]?.readRational()?.toFloat(),
            focalLength35mm = tags[TAG_FOCAL_LENGTH_35MM]?.readIntAt(0)?.toFloat(),
            exposureTime = tags[TAG_EXPOSURE_TIME]?.readRational()?.toFloat(),
            fNumber = tags[TAG_F_NUMBER]?.readRational()?.toFloat(),
            iso = tags[TAG_ISO_SPEED]?.readIntAt(0),
        )
    }

    /**
     * Reads one IFD and queues any SubIFDs. Returns the offset of the next chained IFD
     * (or 0 if none). Mutates `tags` and `visited`.
     */
    private fun readIfd(offset: Int, tags: MutableMap<Int, TiffEntry>, visited: MutableSet<Int>): Int {
        if (offset < 0 || offset + 2 > buf.capacity()) return 0
        buf.position(offset)
        val count = buf.short.toInt() and 0xFFFF
        val subIfdOffsets = mutableListOf<Int>()
        for (i in 0 until count) {
            val entryPos = offset + 2 + i * 12
            if (entryPos + 12 > buf.capacity()) break
            buf.position(entryPos)
            val tag = buf.short.toInt() and 0xFFFF
            val type = buf.short.toInt() and 0xFFFF
            val valueCount = buf.int
            val valueOrOffset = buf.int
            val typeSize = TYPE_SIZES.getOrElse(type) { 0 }
            if (typeSize == 0) continue
            val byteLen = valueCount * typeSize
            val valueFileOffset = if (byteLen <= 4) entryPos + 8 else valueOrOffset
            if (valueFileOffset < 0 || valueFileOffset + byteLen > buf.capacity()) continue
            val entry = TiffEntry(tag, type, valueCount, valueFileOffset)
            if (tag == TAG_SUB_IFD || tag == TAG_EXIF_IFD) {
                // Child IFD offsets are stored inline for one entry or as an offset array.
                if (valueCount <= 1) {
                    subIfdOffsets += valueOrOffset
                } else {
                    for (k in 0 until minOf(valueCount, 16)) {
                        val pos = valueOrOffset + k * 4
                        if (pos + 4 > buf.capacity()) break
                        buf.position(pos)
                        subIfdOffsets += buf.int
                    }
                }
            } else if (tag !in tags) {
                // First writer wins: IFD0 has the standardized metadata we want.
                // SubIFDs (added later) would only contain raw-pixel-specific tags.
                tags[tag] = entry
            }
        }
        // Recurse into SubIFDs (DNG puts the raw image tags here, including ColorMatrix etc.)
        for (sub in subIfdOffsets) {
            if (sub == 0 || sub in visited) continue
            visited += sub
            readIfd(sub, tags, visited)
        }
        // Next chained IFD
        val nextPos = offset + 2 + count * 12
        if (nextPos + 4 > buf.capacity()) return 0
        buf.position(nextPos)
        return buf.int
    }

    override fun close() {
        runCatching { channel.close() }
    }

    // ---- Value readers (operate via the outer class's mapped buf) ----

    private inner class TiffEntry(
        val tag: Int,
        val type: Int,
        val count: Int,
        val valueOffset: Int,
    ) {
        /** Reads the value as a single integer (works for SHORT/LONG, returns first entry). */
        /** Read a single RATIONAL (type 5) as Float (num/den). Returns null on any error. */
        fun readRational(): Float? {
            if (type != 5 || count < 1) return null
            val off = valueOffset
            buf.position(off)
            val num = buf.getInt().toLong() and 0xFFFFFFFFL
            val den = buf.getInt().toLong() and 0xFFFFFFFFL
            if (den == 0L) return null
            return (num.toDouble() / den.toDouble()).toFloat()
        }

        fun readIntAt(index: Int): Int {
            return when (type) {
                3 -> {  // SHORT
                    buf.position(valueOffset + index * 2)
                    buf.short.toInt() and 0xFFFF
                }
                4 -> {  // LONG
                    buf.position(valueOffset + index * 4)
                    buf.int
                }
                else -> throw IllegalStateException("Tag $tag is not SHORT/LONG (type=$type)")
            }
        }

        /** Reads an ASCII string value. */
        fun readAscii(): String {
            val bytes = ByteArray(count)
            buf.position(valueOffset)
            buf.get(bytes)
            // Strip trailing null
            val end = bytes.indexOfFirst { it == 0.toByte() }.let { if (it < 0) bytes.size else it }
            return String(bytes, 0, end, Charsets.US_ASCII)
        }

        /** Reads a 3-element RATIONAL array (used by AsShotNeutral). Returns float[3]. */
        fun readRationalArray3(): FloatArray {
            if (type != 5) throw IllegalStateException("Tag $tag is not RATIONAL (type=$type)")
            val out = FloatArray(3)
            for (i in 0 until 3) {
                buf.position(valueOffset + i * 8)
                val num = buf.int
                val den = buf.int
                out[i] = if (den != 0) num.toFloat() / den else 0f
            }
            return out
        }

        /** Reads a 9-element SRATIONAL array as a row-major 3x3 matrix. */
        fun readSrationalMatrix9(): FloatArray {
            if (type != 10 && type != 5) {
                throw IllegalStateException("Tag $tag is not SRATIONAL/RATIONAL (type=$type)")
            }
            val out = FloatArray(9)
            for (i in 0 until 9) {
                buf.position(valueOffset + i * 8)
                val num = buf.int
                val den = buf.int
                out[i] = if (den != 0) num.toFloat() / den else 0f
            }
            return out
        }
    }
}
