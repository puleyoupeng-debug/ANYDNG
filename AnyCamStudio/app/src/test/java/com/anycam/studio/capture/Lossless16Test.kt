package com.anycam.studio.capture

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Lossless16Test {
    @Test
    fun hlgPngWritesDisplayP3HlgCicp() {
        val out = ByteArrayOutputStream()
        val writer = Lossless16.Png16Writer(out, 1, 1, 12, 18)
        writer.writeRow(shortArrayOf(0, 12345.toShort(), -1))
        writer.finish()
        val png = out.toByteArray()
        val at = png.indexOf(byteArrayOf('c'.code.toByte(), 'I'.code.toByte(), 'C'.code.toByte(), 'P'.code.toByte()))
        assertTrue("cICP chunk missing", at > 0)
        assertArrayEquals(byteArrayOf(12, 18, 0, 1), png.copyOfRange(at + 4, at + 8))
    }

    @Test
    fun ordinaryPngDoesNotInventCicp() {
        val out = ByteArrayOutputStream()
        val writer = Lossless16.Png16Writer(out, 1, 1)
        writer.writeRow(shortArrayOf(0, 0, 0))
        writer.finish()
        assertFalse(out.toByteArray().indexOf("cICP".toByteArray()) >= 0)
    }

    private fun ByteArray.indexOf(needle: ByteArray): Int {
        outer@ for (i in 0..size - needle.size) {
            for (j in needle.indices) if (this[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }
}
