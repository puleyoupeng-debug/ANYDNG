package com.anycam.mobile.capture

import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.math.log2
import kotlin.math.round

/** Builds an Ultra HDR JPEG/R container from two already encoded JPEG images. */
object UltraHdrJpeg {

    @JvmField
    val DEFAULT_GAIN_MAP_MAX_LOG2: Double = log2(5.0)

    fun encodeJpegs(
        primaryJpeg: ByteArray,
        gainMapJpeg: ByteArray,
        gainMapMaxLog2: Double = DEFAULT_GAIN_MAP_MAX_LOG2,
    ): ByteArray {
        require(gainMapMaxLog2.isFinite()) { "Gain map maximum must be finite" }

        val formattedMax = String.format(Locale.US, "%.6f", gainMapMaxLog2)
        val gainMapXmp = (
            XMP_PREFIX +
                "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">" +
                "<rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">" +
                "<rdf:Description xmlns:hdrgm=\"http://ns.adobe.com/hdr-gain-map/1.0/\" " +
                "hdrgm:Version=\"1.0\" " +
                "hdrgm:GainMapMin=\"0\" " +
                "hdrgm:GainMapMax=\"$formattedMax\" " +
                "hdrgm:Gamma=\"1\" " +
                "hdrgm:OffsetSDR=\"0\" " +
                "hdrgm:OffsetHDR=\"0\" " +
                "hdrgm:HDRCapacityMin=\"0\" " +
                "hdrgm:HDRCapacityMax=\"$formattedMax\" " +
                "hdrgm:BaseRenditionIsHDR=\"False\"/>" +
                "</rdf:RDF></x:xmpmeta>"
            ).toByteArray(Charsets.UTF_8)
        val encodedGainMap = insertSegments(
            gainMapJpeg,
            listOf(
                JpegSegment(APP1, gainMapXmp),
                JpegSegment(APP2, gainMapIsoPayload(gainMapMaxLog2)),
            ),
        )

        val primaryXmp = (
            XMP_PREFIX +
                "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">" +
                "<rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">" +
                "<rdf:Description xmlns:Container=\"http://ns.google.com/photos/1.0/container/\" " +
                "xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\" " +
                "xmlns:hdrgm=\"http://ns.adobe.com/hdr-gain-map/1.0/\" " +
                "hdrgm:Version=\"1.0\">" +
                "<Container:Directory><rdf:Seq>" +
                "<rdf:li rdf:parseType=\"Resource\"><Container:Item " +
                "Item:Semantic=\"Primary\" Item:Mime=\"image/jpeg\"/></rdf:li>" +
                "<rdf:li rdf:parseType=\"Resource\"><Container:Item " +
                "Item:Semantic=\"GainMap\" Item:Mime=\"image/jpeg\" " +
                "Item:Length=\"${encodedGainMap.size}\"/></rdf:li>" +
                "</rdf:Seq></Container:Directory>" +
                "</rdf:Description></rdf:RDF></x:xmpmeta>"
            ).toByteArray(Charsets.UTF_8)
        val primaryIso = ISO_IDENTIFIER + byteArrayOf(0, 0, 0, 0, 0)
        val placeholderMpf = mpfPayload(0, encodedGainMap.size, 0)
        val insertAt = insertionOffset(primaryJpeg)
        val mpfPayloadStart = insertAt +
            encodedSegmentSize(primaryXmp) + encodedSegmentSize(primaryIso) + 4
        val tiffStart = mpfPayloadStart + MPF_SIGNATURE.size
        val primary = insertSegments(
            primaryJpeg,
            listOf(
                JpegSegment(APP1, primaryXmp),
                JpegSegment(APP2, primaryIso),
                JpegSegment(APP2, placeholderMpf),
            ),
        )

        // The real MPF payload has the same size as the placeholder, so these
        // values remain valid after replacing it in the final primary JPEG.
        val realMpf = mpfPayload(
            primarySize = primary.size,
            gainMapSize = encodedGainMap.size,
            gainMapOffsetFromTiff = primary.size - tiffStart,
        )
        check(realMpf.size == placeholderMpf.size)
        System.arraycopy(realMpf, 0, primary, mpfPayloadStart, realMpf.size)
        return primary + encodedGainMap
    }

    private data class JpegSegment(val marker: Int, val payload: ByteArray)

    private fun insertSegments(jpeg: ByteArray, segments: List<JpegSegment>): ByteArray {
        val insertAt = insertionOffset(jpeg)
        val out = ByteArrayOutputStream()
        out.write(jpeg, 0, insertAt)
        for (segment in segments) {
            require(segment.payload.size <= MAX_PAYLOAD_SIZE) {
                "JPEG segment length exceeds 65535 bytes"
            }
            out.write(0xFF)
            out.write(segment.marker)
            writeU16(out, segment.payload.size + 2)
            out.write(segment.payload)
        }
        out.write(jpeg, insertAt, jpeg.size - insertAt)
        return out.toByteArray()
    }

    private fun insertionOffset(jpeg: ByteArray): Int {
        require(jpeg.size >= 4) { "Invalid JPEG bytes" }
        require(
            jpeg[0] == 0xFF.toByte() && jpeg[1] == 0xD8.toByte() &&
                jpeg[jpeg.size - 2] == 0xFF.toByte() && jpeg[jpeg.size - 1] == 0xD9.toByte(),
        ) { "JPEG must start with SOI and end with EOI" }

        if (jpeg[2] == 0xFF.toByte() && jpeg[3] == APP0.toByte()) {
            require(jpeg.size >= 8) { "Truncated JPEG APP0 segment" }
            val length = readU16(jpeg, 4)
            require(length >= 2) { "Invalid JPEG APP0 segment length" }
            val next = 4 + length
            require(next <= jpeg.size - 2) { "Truncated JPEG APP0 segment" }
            return next
        }
        return 2
    }

    private fun encodedSegmentSize(payload: ByteArray): Int = payload.size + 4

    private fun gainMapIsoPayload(gainMapMaxLog2: Double): ByteArray {
        val scaledMax = round(gainMapMaxLog2 * GAIN_MAP_DENOMINATOR)
        require(scaledMax >= Int.MIN_VALUE.toDouble() && scaledMax <= Int.MAX_VALUE.toDouble()) {
            "Gain map maximum is outside the ISO 21496-1 numeric range"
        }
        val maxNumerator = scaledMax.toInt()
        val values = intArrayOf(
            0, 1, maxNumerator, GAIN_MAP_DENOMINATOR,
            0, 1, maxNumerator, GAIN_MAP_DENOMINATOR,
            1, 1, 0, 1, 0, 1,
        )
        val out = ByteArrayOutputStream()
        out.write(ISO_IDENTIFIER)
        writeU16(out, 0)
        writeU16(out, 0)
        out.write(0x40)
        for (value in values) writeU32(out, value)
        return out.toByteArray()
    }

    private fun mpfPayload(primarySize: Int, gainMapSize: Int, gainMapOffsetFromTiff: Int): ByteArray {
        val tiff = ByteArrayOutputStream(TIFF_SIZE)
        tiff.write(TIFF_HEADER)
        writeU16(tiff, 3)
        writeIfdEntry(tiff, 0xB000, 7, 4, 0x30313030)
        writeIfdEntry(tiff, 0xB001, 4, 1, 2)
        writeIfdEntry(tiff, 0xB002, 7, 32, MP_ENTRY_OFFSET)
        writeU32(tiff, 0)
        writeMpEntry(tiff, 0x00030000, primarySize, 0)
        writeMpEntry(tiff, 0x00000000, gainMapSize, gainMapOffsetFromTiff)
        check(tiff.size() == TIFF_SIZE)
        return MPF_SIGNATURE + tiff.toByteArray()
    }

    private fun writeIfdEntry(
        out: ByteArrayOutputStream,
        tag: Int,
        type: Int,
        count: Int,
        value: Int,
    ) {
        writeU16(out, tag)
        writeU16(out, type)
        writeU32(out, count)
        writeU32(out, value)
    }

    private fun writeMpEntry(
        out: ByteArrayOutputStream,
        attribute: Int,
        size: Int,
        offset: Int,
    ) {
        writeU32(out, attribute)
        writeU32(out, size)
        writeU32(out, offset)
        writeU16(out, 0)
        writeU16(out, 0)
    }

    private fun readU16(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

    private fun writeU16(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun writeU32(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 24) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private const val APP0 = 0xE0
    private const val APP1 = 0xE1
    private const val APP2 = 0xE2
    private const val MAX_PAYLOAD_SIZE = 0xFFFF - 2
    private const val GAIN_MAP_DENOMINATOR = 1 shl 20
    private const val TIFF_SIZE = 82
    private const val MP_ENTRY_OFFSET = 50
    private const val XMP_PREFIX = "http://ns.adobe.com/xap/1.0/\u0000"

    private val ISO_IDENTIFIER = "urn:iso:std:iso:ts:21496:-1\u0000".toByteArray(Charsets.US_ASCII)
    private val MPF_SIGNATURE = byteArrayOf('M'.code.toByte(), 'P'.code.toByte(), 'F'.code.toByte(), 0)
    private val TIFF_HEADER = byteArrayOf(
        'M'.code.toByte(), 'M'.code.toByte(), 0, 42, 0, 0, 0, 8,
    )
}
