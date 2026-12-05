package com.anycam.mobile.capture

import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * Minimal streaming writers for 16-bit-per-channel lossless export.
 * Rows arrive one at a time so full-resolution exports never need a second
 * full-size image buffer in memory.
 */
object Lossless16 {

    interface Writer {
        fun writeRow(row: ShortArray)
        fun finish()
    }

    // ---------------- PNG (truecolour, 16-bit, non-interlaced) ----------------

    class Png16Writer(
        private val out: OutputStream,
        private val width: Int,
        private val height: Int,
        /** When non-null, emit a cICP chunk (ITU-T H.273 code points) right after IHDR. */
        private val cicpPrimaries: Int? = null,
        /** Transfer characteristics code point; only used when [cicpPrimaries] is non-null. */
        private val cicpTransfer: Int = 0,
    ) : Writer {

        private val deflater = Deflater(Deflater.BEST_COMPRESSION)
        private val compressed = ByteArray(1 shl 16)
        private val chunk = ByteArrayOutputStream(IDAT_CHUNK_SIZE + 1)
        private val crc = CRC32()
        private val rowBytes = ByteArray(1 + width * 6)

        init {
            out.write(PNG_SIGNATURE)
            val ihdr = ByteArray(13)
            putIntBE(ihdr, 0, width)
            putIntBE(ihdr, 4, height)
            ihdr[8] = 16        // bit depth
            ihdr[9] = 2         // colour type: truecolour
            ihdr[10] = 0        // compression
            ihdr[11] = 0        // filter
            ihdr[12] = 0        // interlace
            writeChunk("IHDR", ihdr)
            // cICP chunk: colour_primaries, transfer_characteristics, matrix_coefficients=0,
            // full_range_flag=0 (ITU-T H.273 / ISO/IEC 23001-17). HLG output passes (12, 18).
            if (cicpPrimaries != null) {
                writeChunk(
                    "cICP",
                    byteArrayOf(
                        cicpPrimaries.toByte(),
                        cicpTransfer.toByte(),
                        0, // matrix coefficients: RGB
                        0, // range flag
                    ),
                )
            }
        }

        override fun writeRow(row: ShortArray) {
            rowBytes[0] = 0 // filter type: none
            var p = 1
            var j = 0
            while (j < row.size) {
                val v = row[j].toInt() and 0xFFFF
                rowBytes[p++] = (v ushr 8).toByte()
                rowBytes[p++] = (v and 0xFF).toByte()
                j++
            }
            deflater.setInput(rowBytes)
            drain()
        }

        private fun drain() {
            while (!deflater.needsInput()) {
                val n = deflater.deflate(compressed)
                if (n <= 0) break
                chunk.write(compressed, 0, n)
                if (chunk.size() >= IDAT_CHUNK_SIZE) flushChunk()
            }
        }

        override fun finish() {
            deflater.finish()
            while (!deflater.finished()) {
                val n = deflater.deflate(compressed)
                if (n > 0) {
                    chunk.write(compressed, 0, n)
                    if (chunk.size() >= IDAT_CHUNK_SIZE) flushChunk()
                }
            }
            flushChunk()
            writeChunk("IEND", EMPTY)
            out.flush()
            deflater.end()
        }

        private fun flushChunk() {
            if (chunk.size() == 0) return
            val data = chunk.toByteArray()
            chunk.reset()
            writeChunk("IDAT", data)
        }

        private fun writeChunk(type: String, data: ByteArray) {
            writeIntBE(out, data.size)
            val t = type.toByteArray(Charsets.US_ASCII)
            out.write(t)
            out.write(data)
            crc.reset()
            crc.update(t)
            crc.update(data)
            writeIntBE(out, crc.value.toInt())
        }
    }

    // ---------------- Baseline TIFF (uncompressed RGB, 16-bit, LE) ----------------

    class Tiff16Writer(
        out: OutputStream,
        private val width: Int,
        private val height: Int,
    ) : Writer {

        private val bos = BufferedOutputStream(out, 1 shl 18)

        init {
            writeHeader()
        }

        private fun writeHeader() {
            bos.write('I'.code); bos.write('I'.code)
            le16(42)
            le32(8)

            le16(12) // entry count
            entry(256, 3, 1, width)                    // ImageWidth
            entry(257, 3, 1, height)                   // ImageLength
            entry(258, 3, 3, BPS_OFFSET)               // BitsPerSample
            entry(259, 3, 1, 1)                        // Compression = none
            entry(262, 3, 1, 2)                        // Photometric = RGB
            entry(273, 4, 1, DATA_OFFSET)              // StripOffsets
            entry(277, 3, 1, 3)                        // SamplesPerPixel
            entry(278, 4, 1, height)                   // RowsPerStrip
            entry(279, 4, 1, width * height * 6)       // StripByteCounts
            entry(282, 5, 1, XRES_OFFSET)              // XResolution
            entry(283, 5, 1, YRES_OFFSET)              // YResolution
            entry(296, 3, 1, 2)                        // ResolutionUnit = inch
            le32(0)                                    // next IFD

            le16(16); le16(16); le16(16)               // BitsPerSample values
            le32(72); le32(1)                          // XResolution 72/1
            le32(72); le32(1)                          // YResolution 72/1
        }

        override fun writeRow(row: ShortArray) {
            var j = 0
            while (j < row.size) {
                val v = row[j].toInt() and 0xFFFF
                bos.write(v and 0xFF)
                bos.write((v ushr 8) and 0xFF)
                j++
            }
        }

        override fun finish() {
            bos.flush()
        }

        private fun entry(tag: Int, type: Int, count: Int, value: Int) {
            le16(tag); le16(type); le32(count); le32(value)
        }

        private fun le16(v: Int) {
            bos.write(v and 0xFF)
            bos.write((v ushr 8) and 0xFF)
        }

        private fun le32(v: Int) {
            bos.write(v and 0xFF)
            bos.write((v ushr 8) and 0xFF)
            bos.write((v ushr 16) and 0xFF)
            bos.write((v ushr 24) and 0xFF)
        }

        companion object {
            // header 8 + IFD (2 + 12*12 + 4) = 158
            private const val BPS_OFFSET = 158
            private const val XRES_OFFSET = 164
            private const val YRES_OFFSET = 172
            private const val DATA_OFFSET = 180
        }
    }

    private const val IDAT_CHUNK_SIZE = 1 shl 20

    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(),
        0x0D, 0x0A, 0x1A, 0x0A,
    )

    private val EMPTY = ByteArray(0)

    private fun putIntBE(a: ByteArray, off: Int, v: Int) {
        a[off] = (v ushr 24).toByte()
        a[off + 1] = (v ushr 16).toByte()
        a[off + 2] = (v ushr 8).toByte()
        a[off + 3] = v.toByte()
    }

    private fun writeIntBE(out: OutputStream, v: Int) {
        out.write(v ushr 24)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }
}
