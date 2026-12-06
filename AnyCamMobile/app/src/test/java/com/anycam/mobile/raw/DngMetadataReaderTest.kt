package com.anycam.mobile.raw

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Test

class DngMetadataReaderTest {
    @Test
    fun reads35mmFocalLengthFromExifChildIfd() {
        val bytes = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(0, 'I'.code.toByte()); put(1, 'I'.code.toByte())
            putShort(2, 42); putInt(4, 8)
            putShort(8, 1)
            putShort(10, 34665.toShort()); putShort(12, 4)
            putInt(14, 1); putInt(18, 26); putInt(22, 0)
            putShort(26, 1)
            putShort(28, 41989.toShort()); putShort(30, 3)
            putInt(32, 1); putShort(36, 50); putShort(38, 0)
            putInt(40, 0)
        }.array()
        val file = File.createTempFile("anycam-focal", ".dng")
        try {
            file.writeBytes(bytes)
            val metadata = DngMetadataReader(file).use { it.read() }
            assertEquals(50f, metadata.focalLength35mm!!, 0f)
        } finally {
            file.delete()
        }
    }

    @Test
    fun readsSignedBaselineExposure() {
        val bytes = ByteBuffer.allocate(34).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(0, 'I'.code.toByte()); put(1, 'I'.code.toByte())
            putShort(2, 42); putInt(4, 8)
            putShort(8, 1)
            putShort(10, 50730.toShort()); putShort(12, 10)
            putInt(14, 1); putInt(18, 26); putInt(22, 0)
            putInt(26, -1); putInt(30, 4)
        }.array()
        val file = File.createTempFile("anycam-baseline", ".dng")
        try {
            file.writeBytes(bytes)
            val metadata = DngMetadataReader(file).use { it.read() }
            assertEquals(-0.25f, metadata.baselineExposure, 0f)
        } finally {
            file.delete()
        }
    }
}
