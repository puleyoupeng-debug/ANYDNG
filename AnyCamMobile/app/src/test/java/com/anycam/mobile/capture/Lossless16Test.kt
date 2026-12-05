package com.anycam.mobile.capture

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.io.path.createTempFile
import kotlin.io.path.readBytes

/** Pure-JVM unit tests for [Lossless16.Png16Writer] cICP chunk emission. */
class Lossless16Test {

    private data class PngChunk(val type: String, val data: ByteArray)

    private val pngSignature = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )

    private fun encodePng(cicpPrimaries: Int? = null, cicpTransfer: Int = 0): ByteArray {
        val bos = ByteArrayOutputStream()
        val writer = Lossless16.Png16Writer(bos, width = 4, height = 2, cicpPrimaries, cicpTransfer)
        val row = ShortArray(4 * 3) { it.toShort() }
        writer.writeRow(row)
        writer.writeRow(row)
        writer.finish()
        return bos.toByteArray()
    }

    private fun parseChunks(png: ByteArray): List<PngChunk> {
        assertTrue("bad PNG signature", png.copyOfRange(0, 8).contentEquals(pngSignature))
        val chunks = ArrayList<PngChunk>()
        var off = 8
        while (off < png.size) {
            val len = readInt32BE(png, off); off += 4
            val type = String(png, off, 4, Charsets.US_ASCII); off += 4
            val data = png.copyOfRange(off, off + len); off += len
            off += 4 // CRC
            chunks.add(PngChunk(type, data))
            if (type == "IEND") break
        }
        return chunks
    }

    private fun readInt32BE(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or
            ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or
            (b[off + 3].toInt() and 0xFF)

    @Test
    fun defaultPngHasNoCicpChunk() {
        val png = encodePng()
        val chunks = parseChunks(png)
        val types = chunks.map { it.type }
        assertTrue("IHDR missing", types.contains("IHDR"))
        assertTrue("IDAT missing", types.contains("IDAT"))
        assertTrue("IEND missing", types.contains("IEND"))
        assertFalse("default PNG must not contain cICP", types.contains("cICP"))
    }

    @Test
    fun hlgPngWritesCorrectCicpChunk() {
        val png = encodePng(cicpPrimaries = 12, cicpTransfer = 18) // Display P3 + HLG
        val chunks = parseChunks(png)
        val types = chunks.map { it.type }
        assertTrue("cICP missing", types.contains("cICP"))

        val cIcp = chunks.single { it.type == "cICP" }
        assertArrayEquals(
            "cICP data must be [primaries, transfer, matrix=0, range=0]",
            byteArrayOf(12, 18, 0, 0),
            cIcp.data,
        )

        // cICP must sit between IHDR and IDAT.
        val ihdrIdx = types.indexOf("IHDR")
        val cicpIdx = types.indexOf("cICP")
        val idatIdx = types.indexOf("IDAT")
        assertEquals("cICP must immediately follow IHDR", ihdrIdx + 1, cicpIdx)
        assertTrue("cICP must precede IDAT", cicpIdx < idatIdx)
    }

    @Test
    fun writesCicpToFileAndReadsBack() {
        val tmp = createTempFile("anycam_cicp_", ".png").toFile()
        try {
            tmp.outputStream().use { out ->
                val writer = Lossless16.Png16Writer(out, width = 2, height = 1, cicpPrimaries = 12, cicpTransfer = 18)
                writer.writeRow(ShortArray(6) { it.toShort() })
                writer.finish()
            }
            val chunks = parseChunks(tmp.readBytes())
            val cIcp = chunks.single { it.type == "cICP" }
            assertArrayEquals(byteArrayOf(12, 18, 0, 0), cIcp.data)
        } finally {
            tmp.delete()
        }
    }
}
