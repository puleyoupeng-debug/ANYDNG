package com.anycam.mobile.capture

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UltraHdrJpegTest {

    @Test
    fun writesContainerGainMapMetadataAndExactMpfOffsets() {
        val output = UltraHdrJpeg.encodeJpegs(
            primaryJpeg = jpeg(app0(), app(0xE1, ascii("original-primary"))),
            gainMapJpeg = jpeg(app0(), app(0xED, ascii("original-gain-map"))),
        )

        assertEquals(0xFF, output[0].toInt() and 0xFF)
        assertEquals(0xD8, output[1].toInt() and 0xFF)
        assertEquals(0xFF, output[output.size - 2].toInt() and 0xFF)
        assertEquals(0xD9, output[output.size - 1].toInt() and 0xFF)

        val primarySegments = readSegments(output, 0)
        val primaryXmp = xmpText(output, primarySegments)
        assertTrue(primaryXmp.contains(CONTAINER_NAMESPACE))
        assertTrue(primaryXmp.contains(ITEM_NAMESPACE))
        assertTrue(primaryXmp.contains(HDRGM_NAMESPACE))
        assertTrue(primaryXmp.contains("hdrgm:Version=\"1.0\""))

        val mpf = readMpf(output, primarySegments)
        assertMpfPointsToGainMap(output, mpf)
        assertEquals(output.size - mpf.primarySize, mpf.gainMapSize)
        assertEquals(0xFF, output[mpf.primarySize - 2].toInt() and 0xFF)
        assertEquals(0xD9, output[mpf.primarySize - 1].toInt() and 0xFF)

        val gainMapSegments = readSegments(output, mpf.primarySize)
        val gainMapXmp = xmpText(output, gainMapSegments)
        assertTrue(gainMapXmp.contains(HDRGM_NAMESPACE))
        assertTrue(gainMapXmp.contains("hdrgm:Version=\"1.0\""))
        assertTrue(gainMapXmp.contains("hdrgm:BaseRenditionIsHDR=\"False\""))

        val primaryIso = isoPayloads(output, primarySegments)
        val gainMapIso = isoPayloads(output, gainMapSegments)
        assertEquals(1, primaryIso.size)
        assertEquals(1, gainMapIso.size)
        val primaryIsoPayload = primaryIso.single()
        assertEquals(ISO_IDENTIFIER.size + 5, primaryIsoPayload.size)
        assertArrayEquals(ISO_IDENTIFIER, primaryIsoPayload.copyOf(ISO_IDENTIFIER.size))
        assertArrayEquals(
            ByteArray(5),
            primaryIsoPayload.copyOfRange(ISO_IDENTIFIER.size, primaryIsoPayload.size),
        )
        assertEquals(ISO_IDENTIFIER.size + 5 + 14 * 4, gainMapIso.single().size)
        assertTrue(gainMapIso.single().copyOfRange(0, ISO_IDENTIFIER.size).contentEquals(ISO_IDENTIFIER))
        assertEquals(0x40, gainMapIso.single()[ISO_IDENTIFIER.size + 4].toInt() and 0xFF)

        val match = requireNotNull(GAIN_MAP_LENGTH.find(primaryXmp))
        val declaredGainMapLength = match.groupValues[1].toInt()
        assertEquals(mpf.gainMapSize, declaredGainMapLength)
        assertEquals(output.size - mpf.primarySize, declaredGainMapLength)
    }

    @Test
    fun changingOriginalPrimaryAppSegmentLengthKeepsOffsetsExact() {
        val gainMap = jpeg(app0())
        val shortPrimary = jpeg(app0(), app(0xE1, ByteArray(3) { it.toByte() }))
        val longPrimary = jpeg(app0(), app(0xE1, ByteArray(67) { (it * 3).toByte() }))
        val shortOutput = UltraHdrJpeg.encodeJpegs(shortPrimary, gainMap)
        val longOutput = UltraHdrJpeg.encodeJpegs(longPrimary, gainMap)

        val shortMpf = readMpf(shortOutput, readSegments(shortOutput, 0))
        val longMpf = readMpf(longOutput, readSegments(longOutput, 0))
        assertMpfPointsToGainMap(shortOutput, shortMpf)
        assertMpfPointsToGainMap(longOutput, longMpf)
        assertEquals(
            shortMpf.primarySize + longPrimary.size - shortPrimary.size,
            longMpf.primarySize,
        )
        assertEquals(shortMpf.gainMapSize, longMpf.gainMapSize)
        assertArrayEquals(
            shortOutput.copyOfRange(shortMpf.primarySize, shortOutput.size),
            longOutput.copyOfRange(longMpf.primarySize, longOutput.size),
        )
    }

    @Test
    fun insertsAfterApp0AndPreservesOriginalSegments() {
        val originalPrimaryApp1 = app(0xE1, ascii("keep-primary-app1"))
        val originalPrimaryApp13 = app(0xED, byteArrayOf(1, 3, 5, 7))
        val originalGainMapApp15 = app(0xEF, byteArrayOf(2, 4, 6, 8))
        val output = UltraHdrJpeg.encodeJpegs(
            jpeg(app0(), originalPrimaryApp1, originalPrimaryApp13),
            jpeg(app0(), originalGainMapApp15),
        )

        val primary = readSegments(output, 0)
        assertEquals(listOf(0xE0, 0xE1, 0xE2, 0xE2, 0xE1, 0xED), primary.map { it.marker })
        assertArrayEquals(JFIF_PAYLOAD, payload(output, primary[0]))
        assertArrayEquals(ascii("keep-primary-app1"), payload(output, primary[4]))
        assertArrayEquals(byteArrayOf(1, 3, 5, 7), payload(output, primary[5]))

        val mpf = readMpf(output, primary)
        val gainMap = readSegments(output, mpf.primarySize)
        assertEquals(listOf(0xE0, 0xE1, 0xE2, 0xEF), gainMap.map { it.marker })
        assertArrayEquals(JFIF_PAYLOAD, payload(output, gainMap[0]))
        assertArrayEquals(byteArrayOf(2, 4, 6, 8), payload(output, gainMap[3]))
    }

    @Test
    fun rejectsInvalidJpegs() {
        val valid = jpeg()
        val invalidPrimaryInputs = listOf(
            byteArrayOf(),
            byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()),
            byteArrayOf(0, 0, 0xFF.toByte(), 0xD9.toByte()),
            byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0, 0),
            byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0xFF.toByte(), 0xD9.toByte()),
            byteArrayOf(
                0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
                0, 1, 0xFF.toByte(), 0xD9.toByte(),
            ),
            byteArrayOf(
                0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
                0, 8, 0, 0xFF.toByte(), 0xD9.toByte(),
            ),
        )
        for (invalid in invalidPrimaryInputs) {
            assertThrows(IllegalArgumentException::class.java) {
                UltraHdrJpeg.encodeJpegs(invalid, valid)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            UltraHdrJpeg.encodeJpegs(valid, byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0, 0))
        }
        assertThrows(IllegalArgumentException::class.java) {
            UltraHdrJpeg.encodeJpegs(valid, byteArrayOf(0, 0, 0xFF.toByte(), 0xD9.toByte()))
        }
    }

    private data class Segment(
        val marker: Int,
        val payloadStart: Int,
        val payloadSize: Int,
    )

    private data class MpfInfo(
        val tiffStart: Int,
        val primarySize: Int,
        val gainMapSize: Int,
        val gainMapOffsetFromTiff: Int,
    )

    private fun readMpf(jpegBytes: ByteArray, segments: List<Segment>): MpfInfo {
        val mpf = segments.single {
            it.marker == 0xE2 && payloadStartsWith(jpegBytes, it, MPF_SIGNATURE)
        }
        val tiffStart = mpf.payloadStart + MPF_SIGNATURE.size
        assertEquals('M'.code, jpegBytes[tiffStart].toInt())
        assertEquals('M'.code, jpegBytes[tiffStart + 1].toInt())
        assertEquals(42, readU16(jpegBytes, tiffStart + 2))
        assertEquals(8, readU32(jpegBytes, tiffStart + 4))

        val ifd = tiffStart + 8
        assertEquals(3, readU16(jpegBytes, ifd))
        assertEquals(0xB000, readU16(jpegBytes, ifd + 2))
        assertEquals(0x30313030, readU32(jpegBytes, ifd + 2 + 8))
        assertEquals(0xB001, readU16(jpegBytes, ifd + 14))
        assertEquals(2, readU32(jpegBytes, ifd + 14 + 8))
        assertEquals(0xB002, readU16(jpegBytes, ifd + 26))
        assertEquals(32, readU32(jpegBytes, ifd + 26 + 4))
        val entriesOffset = readU32(jpegBytes, ifd + 26 + 8)
        assertEquals(50, entriesOffset)
        assertEquals(0, readU32(jpegBytes, ifd + 38))

        val entries = tiffStart + entriesOffset
        assertEquals(0x00030000, readU32(jpegBytes, entries))
        assertEquals(0, readU32(jpegBytes, entries + 8))
        assertEquals(0, readU32(jpegBytes, entries + 16))
        return MpfInfo(
            tiffStart = tiffStart,
            primarySize = readU32(jpegBytes, entries + 4),
            gainMapSize = readU32(jpegBytes, entries + 16 + 4),
            gainMapOffsetFromTiff = readU32(jpegBytes, entries + 16 + 8),
        )
    }

    private fun assertMpfPointsToGainMap(output: ByteArray, mpf: MpfInfo) {
        assertEquals(output.size, mpf.primarySize + mpf.gainMapSize)
        assertEquals(mpf.primarySize, mpf.tiffStart + mpf.gainMapOffsetFromTiff)
        assertEquals(0xFF, output[mpf.primarySize].toInt() and 0xFF)
        assertEquals(0xD8, output[mpf.primarySize + 1].toInt() and 0xFF)
    }

    private fun xmpText(jpegBytes: ByteArray, segments: List<Segment>): String {
        val xmp = segments.single {
            it.marker == 0xE1 && payloadStartsWith(jpegBytes, it, XMP_PREFIX_BYTES)
        }
        return String(payload(jpegBytes, xmp), Charsets.UTF_8).substring(XMP_PREFIX.length)
    }

    private fun isoPayloads(jpegBytes: ByteArray, segments: List<Segment>): List<ByteArray> =
        segments.filter {
            it.marker == 0xE2 && payloadStartsWith(jpegBytes, it, ISO_IDENTIFIER)
        }.map { payload(jpegBytes, it) }

    private fun readSegments(jpegBytes: ByteArray, start: Int): List<Segment> {
        assertEquals(0xFF, jpegBytes[start].toInt() and 0xFF)
        assertEquals(0xD8, jpegBytes[start + 1].toInt() and 0xFF)
        val result = mutableListOf<Segment>()
        var position = start + 2
        while (position + 1 < jpegBytes.size) {
            assertEquals(0xFF, jpegBytes[position].toInt() and 0xFF)
            val marker = jpegBytes[position + 1].toInt() and 0xFF
            if (marker == 0xD9) return result
            val length = readU16(jpegBytes, position + 2)
            assertTrue(length >= 2)
            val payloadStart = position + 4
            result += Segment(marker, payloadStart, length - 2)
            position += 2 + length
        }
        throw AssertionError("JPEG has no EOI")
    }

    private fun payloadStartsWith(jpegBytes: ByteArray, segment: Segment, prefix: ByteArray): Boolean {
        if (segment.payloadSize < prefix.size) return false
        return prefix.indices.all { jpegBytes[segment.payloadStart + it] == prefix[it] }
    }

    private fun payload(jpegBytes: ByteArray, segment: Segment): ByteArray =
        jpegBytes.copyOfRange(segment.payloadStart, segment.payloadStart + segment.payloadSize)

    private fun jpeg(vararg segments: ByteArray): ByteArray {
        var result = byteArrayOf(0xFF.toByte(), 0xD8.toByte())
        for (segment in segments) result += segment
        return result + byteArrayOf(0xFF.toByte(), 0xD9.toByte())
    }

    private fun app0(): ByteArray = app(0xE0, JFIF_PAYLOAD)

    private fun app(marker: Int, payload: ByteArray): ByteArray {
        val length = payload.size + 2
        return byteArrayOf(
            0xFF.toByte(), marker.toByte(),
            (length ushr 8).toByte(), length.toByte(),
        ) + payload
    }

    private fun readU16(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

    private fun readU32(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    private fun ascii(value: String): ByteArray = value.toByteArray(Charsets.US_ASCII)

    companion object {
        private const val XMP_PREFIX = "http://ns.adobe.com/xap/1.0/\u0000"
        private const val CONTAINER_NAMESPACE =
            "xmlns:Container=\"http://ns.google.com/photos/1.0/container/\""
        private const val ITEM_NAMESPACE =
            "xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\""
        private const val HDRGM_NAMESPACE =
            "xmlns:hdrgm=\"http://ns.adobe.com/hdr-gain-map/1.0/\""

        private val GAIN_MAP_LENGTH =
            Regex("Item:Semantic=\"GainMap\"[^>]*Item:Length=\"(\\d+)\"")
        private val XMP_PREFIX_BYTES = XMP_PREFIX.toByteArray(Charsets.US_ASCII)
        private val ISO_IDENTIFIER =
            "urn:iso:std:iso:ts:21496:-1\u0000".toByteArray(Charsets.US_ASCII)
        private val MPF_SIGNATURE = byteArrayOf('M'.code.toByte(), 'P'.code.toByte(), 'F'.code.toByte(), 0)
        private val JFIF_PAYLOAD = byteArrayOf(
            'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 0,
            1, 2, 0, 0, 1, 0, 1, 0, 0,
        )
    }
}
