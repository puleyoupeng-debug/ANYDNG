package com.anycam.mobile.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.ln

/**
 * Pure-JVM unit tests for [UltraHdrJpeg]. Asserts the Ultra HDR container structure without
 * needing an Android device or image decoder.
 */
class UltraHdrJpegTest {

    private val log2_5 = ln(5.0) / ln(2.0) // ≈ 2.321928

    // -------------------------------------------------------------------------------- helpers

    private fun soi() = byteArrayOf(0xFF.toByte(), 0xD8.toByte())
    private fun eoi() = byteArrayOf(0xFF.toByte(), 0xD9.toByte())

    /** Minimal JPEG: SOI + payload + EOI (no APP0). */
    private fun miniJpeg(payload: ByteArray): ByteArray = soi() + payload + eoi()

    /** JPEG with a leading JFIF APP0 (length 0x0010) to exercise the APP0-skip branch. */
    private fun jpegWithApp0(payload: ByteArray): ByteArray {
        val app0 = byteArrayOf(0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10) +
            "JFIF\u0000".toByteArray(Charsets.US_ASCII) +
            byteArrayOf(0x01, 0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00)
        return soi() + app0 + payload + eoi()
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

    private fun containsBytes(haystack: ByteArray, needle: ByteArray): Boolean =
        indexOf(haystack, needle) >= 0

    private fun readInt32BE(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or
            ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or
            (b[off + 3].toInt() and 0xFF)

    private fun readUInt16BE(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    // -------------------------------------------------------------------------------- tests

    @Test
    fun encodesUltraHdrContainerWithDefaultGainMapMax() {
        val primary = jpegWithApp0("PRIMARY-IMAGE-PAYLOAD-0123456789".toByteArray(Charsets.US_ASCII))
        val gainmap = miniJpeg("GAINMAP-IMAGE-PAYLOAD-abcdefghij".toByteArray(Charsets.US_ASCII))

        val out = UltraHdrJpeg.encodeJpegs(primary, gainmap)

        // 1. SOI at the very start.
        assertEquals(0xFF, out[0].toInt() and 0xFF)
        assertEquals(0xD8, out[1].toInt() and 0xFF)

        // ISO-8859-1 maps every byte 1:1, so ASCII substring search is byte-exact.
        val text = String(out, Charsets.ISO_8859_1)

        // 2. hdrgm XMP present, with GainMapMax ≈ log2(5).
        assertTrue("missing hdrgm XMP", text.contains("hdrgm"))
        val parsed = parseXmpFloat(text, "hdrgm:GainMapMax=\"")
        assertEquals("default gainMapMaxLog2 should be log2(5)", log2_5, parsed.toDouble(), 1e-4)

        // 3. ISO 21496-1 APP2: URN + NUL terminator + 5 header bytes. Primary header is 5 zero
        //    bytes; gain-map header is >HHB(0, 0, 0x40) = 0x00 0x00 0x00 0x00 0x40 (after the NUL).
        val urn = "urn:iso:std:iso:ts:21496:-1".toByteArray(Charsets.US_ASCII)
        assertTrue("missing ISO URN", containsBytes(out, urn))
        assertTrue(
            "missing primary ISO APP2 (URN + NUL + 5 zero header bytes)",
            containsBytes(out, urn + byteArrayOf(0x00, 0x00, 0x00, 0x00, 0x00, 0x00)),
        )
        assertTrue(
            "missing gain-map ISO APP2 header (URN + NUL + 0x00 0x00 0x00 0x00 0x40)",
            containsBytes(out, urn + byteArrayOf(0x00, 0x00, 0x00, 0x00, 0x00, 0x40)),
        )

        // 4. MPF marker present.
        assertTrue("missing MPF marker", containsBytes(out, "MPF\u0000".toByteArray(Charsets.US_ASCII)))

        // 5. Primary and gain-map image bytes are preserved verbatim. Segments are injected right
        //    after SOI (or after a leading APP0), so we check the distinctive image payloads.
        val primaryPayload = "PRIMARY-IMAGE-PAYLOAD-0123456789".toByteArray(Charsets.US_ASCII)
        val gainmapPayload = "GAINMAP-IMAGE-PAYLOAD-abcdefghij".toByteArray(Charsets.US_ASCII)
        assertTrue("primary payload missing", containsBytes(out, primaryPayload))
        assertTrue("gainmap payload missing", containsBytes(out, gainmapPayload))
        // The leading APP0 is kept (segments are inserted after it), exercising the APP0-skip path.
        assertTrue("primary APP0 not preserved", containsBytes(out, primary.copyOfRange(0, 18)))
        // The gain-map JPEG is appended after the primary, so its post-SOI tail ends the file.
        val gmTail = gainmap.copyOfRange(2, gainmap.size)
        assertTrue(
            "gain-map body missing",
            out.copyOfRange(out.size - gmTail.size, out.size).contentEquals(gmTail),
        )
        // Primary EOI immediately precedes gain-map SOI at the concatenation boundary.
        assertTrue("bad primary/gainmap boundary", containsBytes(out, eoi() + soi()))

        // 6. Container XMP Item:Length equals the gain-map JPEG size recorded in the MPF.
        val mpf = parseMpf(out)
        val itemLen = parseXmpInt(text, "Item:Length=\"")
        assertEquals("Container Item:Length != MPF gainmap size", mpf.gmSize, itemLen)

        // 7. MPF offsets / lengths are self-consistent: primary + gainmap == total, and the
        //    gain-map offset (measured from the TIFF header) points exactly at the appended data.
        assertEquals("primary + gainmap != total", out.size, mpf.priSize + mpf.gmSize)
        val tiffStart = mpf.mpfPos + 4
        assertEquals(
            "gain-map offset mismatch",
            mpf.priSize - tiffStart,
            mpf.gmOffsetFromTiff,
        )
        assertTrue(mpf.priSize > 0)
        assertTrue(mpf.gmSize > 0)
    }

    @Test
    fun explicitGainMapMaxLog2IsPropagated() {
        val primary = miniJpeg("P".toByteArray())
        val gainmap = miniJpeg("G".toByteArray())
        val out = UltraHdrJpeg.encodeJpegs(primary, gainmap, gainMapMaxLog2 = 3.0f)
        val text = String(out, Charsets.ISO_8859_1)
        assertEquals(3.0, parseXmpFloat(text, "hdrgm:GainMapMax=\"").toDouble(), 1e-4)
        assertEquals(3.0, parseXmpFloat(text, "hdrgm:HDRCapacityMax=\"").toDouble(), 1e-4)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNonJpegPrimary() {
        UltraHdrJpeg.encodeJpegs(byteArrayOf(0x00, 0x00), miniJpeg("G".toByteArray()))
    }

    // -------------------------------------------------------------------------------- parsing

    private fun parseXmpFloat(text: String, key: String): Float {
        val idx = text.indexOf(key)
        assertTrue("missing key $key", idx >= 0)
        val start = idx + key.length
        val end = text.indexOf('"', start)
        assertTrue("unterminated value for $key", end > start)
        return text.substring(start, end).toFloat()
    }

    private fun parseXmpInt(text: String, key: String): Int {
        val idx = text.indexOf(key)
        assertTrue("missing key $key", idx >= 0)
        val start = idx + key.length
        val end = text.indexOf('"', start)
        assertTrue("unterminated value for $key", end > start)
        return text.substring(start, end).toInt()
    }

    private data class MpfInfo(
        val mpfPos: Int,
        val priSize: Int,
        val gmSize: Int,
        val gmOffsetFromTiff: Int,
    )

    private fun parseMpf(out: ByteArray): MpfInfo {
        val mpfPos = indexOf(out, "MPF\u0000".toByteArray(Charsets.US_ASCII))
        assertTrue("MPF marker not found", mpfPos >= 0)
        val tiffStart = mpfPos + 4
        // Big-endian TIFF header.
        assertEquals('M'.code, out[tiffStart].toInt() and 0xFF)
        assertEquals('M'.code, out[tiffStart + 1].toInt() and 0xFF)
        assertEquals(0x002A, readUInt16BE(out, tiffStart + 2))
        val ifdOffset = readInt32BE(out, tiffStart + 4)
        val ifd = tiffStart + ifdOffset
        val entryCount = readUInt16BE(out, ifd)
        var mpEntryOffset = -1
        for (i in 0 until entryCount) {
            val e = ifd + 2 + i * 12
            val tag = readUInt16BE(out, e)
            if (tag == 0xB002) { // MPEntry
                mpEntryOffset = readInt32BE(out, e + 8)
            }
        }
        assertTrue("MPEntry tag not found", mpEntryOffset >= 0)
        val mp = tiffStart + mpEntryOffset
        val priSize = readInt32BE(out, mp + 4)
        val gmSize = readInt32BE(out, mp + 16 + 4)
        val gmOffset = readInt32BE(out, mp + 16 + 8)
        return MpfInfo(mpfPos, priSize, gmSize, gmOffset)
    }
}
