package com.anycam.mobile.capture

import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * Ultra HDR JPEG container writer (Android / ISO 21496-1 gain map).
 *
 * Faithfully ported from anycam `core/output.py` (`save_uhdr_jpeg`): concatenates a primary SDR
 * JPEG with a 3-channel gain-map JPEG, inserting the Container XMP directory (with hdrgm
 * metadata), an ISO 21496-1 APP2 marker, and an MPF (Multi-Picture Format) APP2 index whose
 * primary length / gain-map offset are patched in place after insertion.
 *
 * Pure JVM (no Android dependencies) so it can be unit-tested on the host JVM.
 */
object UltraHdrJpeg {

    private const val MARKER_FF = 0xFF
    private const val MARKER_APP1 = 0xE1
    private const val MARKER_APP2 = 0xE2

    private val URN_ISO_21496 = "urn:iso:std:iso:ts:21496:-1".toByteArray(Charsets.US_ASCII)
    private val MPF_MAGIC = "MPF\u0000".toByteArray(Charsets.US_ASCII)
    private const val GAINMAP_DENOM = 1048576

    /**
     * Wraps [primaryJpeg] and [gainMapJpeg] into a single Ultra HDR JPEG byte stream.
     *
     * @param gainMapMaxLog2 peak gain map value in log2 units; defaults to log2(5).
     */
    fun encodeJpegs(
        primaryJpeg: ByteArray,
        gainMapJpeg: ByteArray,
        gainMapMaxLog2: Float = (kotlin.math.ln(5.0) / kotlin.math.ln(2.0)).toFloat(),
    ): ByteArray {
        // 1. Gain-map JPEG: inject hdrgm XMP (APP1) + ISO 21496-1 gain-map metadata (APP2).
        val gmXmp = buildGainMapXmp(gainMapMaxLog2)
        val isoGm = buildIsoGainMap(gainMapMaxLog2)
        val gmJpeg = insertJpegSegments(gainMapJpeg, listOf(MARKER_APP1 to gmXmp, MARKER_APP2 to isoGm))

        // 2. Primary JPEG: inject Container XMP (APP1) + ISO 21496-1 header (APP2) + MPF (APP2).
        val priXmp = buildPrimaryXmp(gmJpeg.size)
        val isoPri = buildIsoPrimary()
        val mpfDummy = buildMpf(gmJpeg.size, priSize = 0, gmOffsetFromTiff = 0)
        val priTmp = insertJpegSegments(
            primaryJpeg,
            listOf(MARKER_APP1 to priXmp, MARKER_APP2 to isoPri, MARKER_APP2 to mpfDummy),
        )

        // 3. Patch MPF in place: primary size = whole primary JPEG length; gain-map offset is
        //    measured from the TIFF header start (right after the "MPF\0" identifier) to the end
        //    of the primary, which is exactly where the appended gain-map begins.
        val mpfPos = indexOf(priTmp, MPF_MAGIC)
        require(mpfPos >= 0) { "MPF marker not found after segment insertion" }
        val tiffStart = mpfPos + MPF_MAGIC.size
        val mpfReal = buildMpf(
            gmJpegSize = gmJpeg.size,
            priSize = priTmp.size,
            gmOffsetFromTiff = priTmp.size - tiffStart,
        )
        check(mpfReal.size == mpfDummy.size) { "MPF size changed while patching" }

        val priFinal = priTmp.copyOfRange(0, mpfPos) +
            mpfReal +
            priTmp.copyOfRange(mpfPos + mpfDummy.size, priTmp.size)
        return priFinal + gmJpeg
    }

    // ------------------------------------------------------------------------------------------
    // XMP payloads
    // ------------------------------------------------------------------------------------------

    private fun buildGainMapXmp(gainMapMaxLog2: Float): ByteArray {
        val gmax = format6(gainMapMaxLog2)
        val xmp = ("http://ns.adobe.com/xap/1.0/\u0000" +
            "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">" +
            "<rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">" +
            "<rdf:Description xmlns:hdrgm=\"http://ns.adobe.com/hdr-gain-map/1.0/\" " +
            "hdrgm:Version=\"1.0\" " +
            "hdrgm:GainMapMin=\"0\" " +
            "hdrgm:GainMapMax=\"$gmax\" " +
            "hdrgm:Gamma=\"1\" " +
            "hdrgm:OffsetSDR=\"0\" " +
            "hdrgm:OffsetHDR=\"0\" " +
            "hdrgm:HDRCapacityMin=\"0\" " +
            "hdrgm:HDRCapacityMax=\"$gmax\" " +
            "hdrgm:BaseRenditionIsHDR=\"False\"/>" +
            "</rdf:RDF></x:xmpmeta>")
        return xmp.toByteArray(Charsets.UTF_8)
    }

    private fun buildPrimaryXmp(gmJpegSize: Int): ByteArray {
        val xmp = ("http://ns.adobe.com/xap/1.0/\u0000" +
            "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">" +
            "<rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">" +
            "<rdf:Description xmlns:Container=\"http://ns.google.com/photos/1.0/container/\" " +
            "xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\" " +
            "xmlns:hdrgm=\"http://ns.adobe.com/hdr-gain-map/1.0/\" " +
            "hdrgm:Version=\"1.0\">" +
            "<Container:Directory><rdf:Seq>" +
            "<rdf:li rdf:parseType=\"Resource\"><Container:Item Item:Semantic=\"Primary\" Item:Mime=\"image/jpeg\"/></rdf:li>" +
            "<rdf:li rdf:parseType=\"Resource\"><Container:Item Item:Semantic=\"GainMap\" Item:Mime=\"image/jpeg\" Item:Length=\"$gmJpegSize\"/></rdf:li>" +
            "</rdf:Seq></Container:Directory>" +
            "</rdf:Description></rdf:RDF></x:xmpmeta>")
        return xmp.toByteArray(Charsets.UTF_8)
    }

    // ------------------------------------------------------------------------------------------
    // ISO 21496-1 APP2 payloads
    // ------------------------------------------------------------------------------------------

    /** Primary: URN + NUL terminator + 5 zero header bytes (no per-image metadata). */
    private fun buildIsoPrimary(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(URN_ISO_21496)
        out.write(0) // NUL terminator
        repeat(5) { out.write(0) } // 5 header bytes
        return out.toByteArray()
    }

    /**
     * Gain-map: URN + NUL + `>HHB` (0, 0, 0x40) + 14 big-endian signed 32-bit ints describing
     * the gain-map reconstruction (GainMapMin/Max as gmax_num/denom, etc.).
     */
    private fun buildIsoGainMap(gainMapMaxLog2: Float): ByteArray {
        val gmaxNum = (gainMapMaxLog2 * GAINMAP_DENOM.toFloat()).roundToInt()
        val out = ByteArrayOutputStream()
        out.write(URN_ISO_21496)
        out.write(0) // NUL terminator
        writeUInt16BE(out, 0)
        writeUInt16BE(out, 0)
        out.write(0x40)
        val ints = intArrayOf(
            0, 1, gmaxNum, GAINMAP_DENOM, // GainMapMin = 0/1, GainMapMax = gmax/denom
            0, 1, gmaxNum, GAINMAP_DENOM, // HDRCapacityMin / Max
            1, 1, 0, 1, 0, 1,            // Gamma, OffsetSDR, OffsetHDR
        )
        for (v in ints) writeInt32BE(out, v)
        return out.toByteArray()
    }

    // ------------------------------------------------------------------------------------------
    // MPF APP2 payload (TIFF big-endian: header + IFD0 + 2 MP entries)
    // ------------------------------------------------------------------------------------------

    private fun buildMpf(gmJpegSize: Int, priSize: Int, gmOffsetFromTiff: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(MPF_MAGIC) // APP2 payload identifier

        // TIFF header (big-endian "MM", magic 0x002A, IFD at offset 8)
        out.write('M'.code); out.write('M'.code)
        writeUInt16BE(out, 0x002A)
        writeInt32BE(out, 8)

        // IFD0: 3 entries
        writeUInt16BE(out, 3)
        writeIfdEntry(out, tag = 0xB000, type = 7, count = 4, value = 0x30313030) // MPFVersion "0100"
        writeIfdEntry(out, tag = 0xB001, type = 4, count = 1, value = 2)          // NumberOfImages = 2
        writeIfdEntry(out, tag = 0xB002, type = 7, count = 32, value = 50)        // MPEntry @ offset 50
        writeInt32BE(out, 0)                                                       // next IFD = none

        // MP entry 0: primary image
        writeMpEntry(out, attribute = 0x00030000, size = priSize, dataOffset = 0)
        // MP entry 1: gain map
        writeMpEntry(out, attribute = 0x00000000, size = gmJpegSize, dataOffset = gmOffsetFromTiff)
        return out.toByteArray()
    }

    private fun writeIfdEntry(out: ByteArrayOutputStream, tag: Int, type: Int, count: Int, value: Int) {
        writeUInt16BE(out, tag)
        writeUInt16BE(out, type)
        writeInt32BE(out, count)
        writeInt32BE(out, value)
    }

    private fun writeMpEntry(out: ByteArrayOutputStream, attribute: Int, size: Int, dataOffset: Int) {
        writeInt32BE(out, attribute)
        writeInt32BE(out, size)
        writeInt32BE(out, dataOffset)
        writeUInt16BE(out, 0)
        writeUInt16BE(out, 0)
    }

    // ------------------------------------------------------------------------------------------
    // JPEG segment insertion (right after SOI, skipping a leading APP0/JFIF if present)
    // ------------------------------------------------------------------------------------------

    private fun insertJpegSegments(jpeg: ByteArray, segments: List<Pair<Int, ByteArray>>): ByteArray {
        require(jpeg.size >= 2 && jpeg[0].toInt() and 0xFF == 0xFF && jpeg[1].toInt() and 0xFF == 0xD8) {
            "Invalid JPEG bytes: missing SOI"
        }
        var pos = 2
        // Skip a leading APP0 (JFIF) segment if present, mirroring a baseline encoder.
        if (jpeg.size >= pos + 4 &&
            jpeg[pos].toInt() and 0xFF == 0xFF &&
            jpeg[pos + 1].toInt() and 0xFF == 0xE0
        ) {
            val l0 = ((jpeg[pos + 2].toInt() and 0xFF) shl 8) or (jpeg[pos + 3].toInt() and 0xFF)
            pos += 2 + l0
        }
        val out = ByteArrayOutputStream(jpeg.size + 1024)
        out.write(jpeg, 0, pos)
        for ((marker, payload) in segments) {
            out.write(MARKER_FF)
            out.write(marker)
            val len = payload.size + 2 // length includes the 2 length bytes
            out.write((len ushr 8) and 0xFF)
            out.write(len and 0xFF)
            out.write(payload)
        }
        out.write(jpeg, pos, jpeg.size - pos)
        return out.toByteArray()
    }

    // ------------------------------------------------------------------------------------------
    // Low-level helpers
    // ------------------------------------------------------------------------------------------

    private fun format6(f: Float): String = String.format(java.util.Locale.US, "%.6f", f)

    private fun writeUInt16BE(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun writeInt32BE(out: ByteArrayOutputStream, v: Int) {
        out.write(v ushr 24)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty()) return 0
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }
}
