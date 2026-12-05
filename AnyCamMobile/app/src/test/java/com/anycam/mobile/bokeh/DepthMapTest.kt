package com.anycam.mobile.bokeh

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DepthMapTest {

    @Test
    fun planeIsUniform() {
        val m = DepthMap.plane(4, 3, 2.5f)
        assertEquals(4, m.width)
        assertEquals(3, m.height)
        assertEquals(12, m.values.size)
        for (v in m.values) assertEquals(2.5f, v, 0f)
    }

    @Test
    fun fromGray8MapsNearToFar() {
        val gray = ByteArray(4) { (it * 85).toByte() } // 0, 85, 170, 255
        val m = DepthMap.fromGray8(gray, 2, 2, nearM = 0.1f, farM = 20.1f)
        assertEquals(0.1f, m.values[0], 1e-4f)            // 0 -> near
        assertEquals(20.1f, m.values[3], 1e-4f)           // 255 -> far
        assertTrue(m.values[1] > m.values[0])
        assertTrue(m.values[2] > m.values[1])
    }

    @Test
    fun fromGray8RejectsMismatch() {
        assertThrows(IllegalArgumentException::class.java) {
            DepthMap.fromGray8(ByteArray(3), 2, 2)
        }
    }

    // ---- NPY round trip ---------------------------------------------------

    @Test
    fun npyRoundTripFloat32() {
        val src = DepthMap(2, 3, floatArrayOf(1f, 2f, 3f, 4f, 5f, 6f))
        val bytes = DepthMap.toNpy(src)
        val back = DepthMap.readNpy(bytes)
        assertEquals(2, back.width)
        assertEquals(3, back.height)
        assertArrayEquals(src.values, back.values, 0f)
    }

    @Test
    fun npyReadFloat64LittleEndian() {
        val data = doubleArrayOf(1.5, -2.25, 3.0, 4.75)
        val bytes = buildNpy("<f8", 2, 2, fortran = false) { buf ->
            for (v in data) buf.putDouble(v)
        }
        val m = DepthMap.readNpy(bytes)
        assertEquals(2, m.width); assertEquals(2, m.height)
        for (i in data.indices) assertEquals(data[i].toFloat(), m.values[i], 1e-5f)
    }

    @Test
    fun npyReadFloat32BigEndian() {
        val data = floatArrayOf(1.5f, -2.25f, 3.0f, 4.75f)
        val bytes = buildNpy(">f4", 2, 2, fortran = false) { buf ->
            for (v in data) buf.putFloat(v)
        }
        val m = DepthMap.readNpy(bytes)
        for (i in data.indices) assertEquals(data[i], m.values[i], 1e-5f)
    }

    @Test
    fun npyReadFloat64BigEndian() {
        val data = doubleArrayOf(1.0, 2.0, 3.0, 4.0)
        val bytes = buildNpy(">f8", 2, 2, fortran = false) { buf ->
            for (v in data) buf.putDouble(v)
        }
        val m = DepthMap.readNpy(bytes)
        for (i in data.indices) assertEquals(data[i].toFloat(), m.values[i], 1e-5f)
    }

    // ---- NPY rejection ----------------------------------------------------

    @Test
    fun npyRejectsBadMagic() {
        val bytes = ByteArray(64)
        bytes[0] = 0x00
        assertThrows(IllegalArgumentException::class.java) { DepthMap.readNpy(bytes) }
    }

    @Test
    fun npyRejectsTruncated() {
        val bytes = DepthMap.toNpy(DepthMap.plane(4, 4, 1f)).copyOf(20)
        assertThrows(IllegalArgumentException::class.java) { DepthMap.readNpy(bytes) }
    }

    @Test
    fun npyRejectsFortranOrder() {
        val bytes = buildNpy("<f4", 2, 2, fortran = true) { buf ->
            for (i in 0 until 4) buf.putFloat(i.toFloat())
        }
        assertThrows(IllegalArgumentException::class.java) { DepthMap.readNpy(bytes) }
    }

    @Test
    fun npyRejectsNonFloatDtype() {
        val bytes = buildNpy("<i4", 2, 2, fortran = false) { buf ->
            for (i in 0 until 4) buf.putInt(i)
        }
        assertThrows(IllegalArgumentException::class.java) { DepthMap.readNpy(bytes) }
    }

    @Test
    fun npyRejectsUnsupportedDtype() {
        val bytes = buildNpy("<f2", 2, 2, fortran = false) { buf ->
            for (i in 0 until 4) buf.putShort(i.toShort())
        }
        assertThrows(IllegalArgumentException::class.java) { DepthMap.readNpy(bytes) }
    }

    @Test
    fun npyRejects1DShape() {
        val bytes = buildNpy("<f4", 1, 4, shapeOverride = listOf(4), fortran = false) { buf ->
            for (i in 0 until 4) buf.putFloat(i.toFloat())
        }
        assertThrows(IllegalArgumentException::class.java) { DepthMap.readNpy(bytes) }
    }

    @Test
    fun npyRejects3DShape() {
        val bytes = buildNpy("<f4", 2, 2, shapeOverride = listOf(2, 2, 2), fortran = false) { buf ->
            for (i in 0 until 8) buf.putFloat(i.toFloat())
        }
        assertThrows(IllegalArgumentException::class.java) { DepthMap.readNpy(bytes) }
    }

    @Test
    fun npyRejectsUnknownVersion() {
        val base = DepthMap.toNpy(DepthMap.plane(2, 2, 1f))
        base[6] = 9
        assertThrows(IllegalArgumentException::class.java) { DepthMap.readNpy(base) }
    }

    // ---- resample ---------------------------------------------------------

    @Test
    fun resamplePreservesCornersWhenUpsampling() {
        val m = DepthMap(2, 2, floatArrayOf(0f, 1f, 2f, 3f))
        val up = m.resample(4, 4)
        assertEquals(4, up.width); assertEquals(4, up.height)
        assertEquals(0f, up.values[0], 0f)                 // top-left corner
        assertEquals(1f, up.values[3], 1e-4f)             // top-right corner
        assertEquals(2f, up.values[12], 1e-4f)            // bottom-left corner
        assertEquals(3f, up.values[15], 1e-4f)           // bottom-right corner
    }

    @Test
    fun resampleSameSizeReturnsEquivalent() {
        val m = DepthMap(3, 2, floatArrayOf(1f, 2f, 3f, 4f, 5f, 6f))
        val same = m.resample(3, 2)
        assertArrayEquals(m.values, same.values, 0f)
    }

    @Test
    fun constructorRejectsBadSize() {
        assertThrows(IllegalArgumentException::class.java) { DepthMap(0, 2, FloatArray(0)) }
        assertThrows(IllegalArgumentException::class.java) { DepthMap(2, 2, FloatArray(3)) }
    }

    @Test
    fun equalityAndHash() {
        val a = DepthMap(2, 1, floatArrayOf(1f, 2f))
        val b = DepthMap(2, 1, floatArrayOf(1f, 2f))
        val c = DepthMap(2, 1, floatArrayOf(1f, 3f))
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertNotEquals(a, c)
        assertFalse(a.equals(null))
        assertFalse(a.equals("x"))
    }

    // ---- helpers ----------------------------------------------------------

    private fun buildNpy(
        descr: String,
        width: Int,
        height: Int,
        fortran: Boolean,
        shapeOverride: List<Int>? = null,
        fillData: (ByteBuffer) -> Unit,
    ): ByteArray {
        val shape = shapeOverride ?: listOf(height, width)
        val header = "{'descr': '$descr', 'fortran_order': ${if (fortran) "True" else "False"}, 'shape': (${shape.joinToString(", ")}), }"
        val prefix = 10
        val pad = ((64 - (prefix + header.length + 1) % 64) % 64)
        val headerLine = header + " ".repeat(pad) + "\n"
        val dataSize = if (descr.contains('8')) 8 else 4
        val totalData = shape.reduce { acc, i -> acc * i } * dataSize
        val out = ByteArray(prefix + headerLine.length + totalData)
        out[0] = 0x93.toByte(); out[1] = 0x4E; out[2] = 0x55; out[3] = 0x4D; out[4] = 0x50; out[5] = 0x59
        out[6] = 1; out[7] = 0
        val hl = headerLine.length
        out[8] = (hl and 0xFF).toByte()
        out[9] = ((hl shr 8) and 0xFF).toByte()
        val hb = headerLine.toByteArray(Charsets.US_ASCII)
        hb.copyInto(out, prefix)
        val order = if (descr.startsWith(">")) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
        val buf = ByteBuffer.wrap(out, prefix + hb.size, totalData).order(order)
        fillData(buf)
        return out
    }

    private fun <T : Throwable> assertThrows(cls: Class<T>, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            if (cls.isInstance(t)) return
            fail("expected ${cls.name} but got ${t::class.java.name}: ${t.message}")
        }
        fail("expected ${cls.name} to be thrown")
    }
}
