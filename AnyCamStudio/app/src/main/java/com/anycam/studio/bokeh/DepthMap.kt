package com.anycam.studio.bokeh

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor
import kotlin.math.min

/** A row-major, two-dimensional metric depth map. Distances are finite metres, greater than zero. */
class DepthMap(
    val width: Int,
    val height: Int,
    val values: FloatArray,
) {
    init {
        val count = checkedPixels(width, height)
        require(values.size == count) { "Depth map has ${values.size} values, expected $count" }
        for (value in values) {
            require(value.isFinite() && value > 0f) { "Depth must be finite and greater than zero" }
        }
    }

    /** Pixel-centre bilinear resampling, without changing the metric units. */
    fun resample(width: Int, height: Int): DepthMap {
        val count = checkedPixels(width, height)
        if (width == this.width && height == this.height) return this
        val out = FloatArray(count)
        for (y in 0 until height) {
            val sy = ((y + 0.5) * this.height / height - 0.5)
                .coerceIn(0.0, (this.height - 1).toDouble()).toFloat()
            val y0 = floor(sy).toInt()
            val y1 = min(y0 + 1, this.height - 1)
            val ty = sy - y0
            for (x in 0 until width) {
                val sx = ((x + 0.5) * this.width / width - 0.5)
                    .coerceIn(0.0, (this.width - 1).toDouble()).toFloat()
                val x0 = floor(sx).toInt()
                val x1 = min(x0 + 1, this.width - 1)
                val tx = sx - x0
                val a = values[y0 * this.width + x0]
                val b = values[y0 * this.width + x1]
                val c = values[y1 * this.width + x0]
                val d = values[y1 * this.width + x1]
                out[y * width + x] = ((a + (b - a) * tx) * (1f - ty) +
                    (c + (d - c) * tx) * ty)
            }
        }
        return DepthMap(width, height, out)
    }

    companion object {
        @JvmStatic
        fun plane(width: Int, height: Int, depth: Float = 1f): DepthMap {
            require(depth.isFinite() && depth > 0f) { "Depth must be finite and greater than zero" }
            return DepthMap(width, height, FloatArray(checkedPixels(width, height)) { depth })
        }

        /**
         * Maps black to [nearM], white to [farM], and intermediate bytes linearly in metres.
         * This is for actual grayscale depth images, not for colour-coded disparity legends.
         */
        @JvmStatic
        fun fromGray8(
            width: Int,
            height: Int,
            gray: ByteArray,
            nearM: Float = 0.1f,
            farM: Float = 20f,
        ): DepthMap {
            val count = checkedPixels(width, height)
            require(gray.size == count) { "Grayscale depth has ${gray.size} bytes, expected $count" }
            require(nearM.isFinite() && farM.isFinite() && nearM > 0f && farM >= nearM) {
                "Require 0 < nearM <= farM"
            }
            val out = FloatArray(count)
            for (i in 0 until count) {
                val t = (gray[i].toInt() and 0xFF) / 255f
                out[i] = nearM + (farM - nearM) * t
            }
            return DepthMap(width, height, out)
        }

        /** Reads an uncompressed NPY v1/v2 float32/float64 HxW array (little- or big-endian). */
        @JvmStatic
        fun readNpy(bytes: ByteArray): DepthMap {
            require(bytes.size >= 10) { "Truncated NPY header" }
            val magic = byteArrayOf(0x93.toByte(), 'N'.code.toByte(), 'U'.code.toByte(),
                'M'.code.toByte(), 'P'.code.toByte(), 'Y'.code.toByte())
            for (i in magic.indices) require(bytes[i] == magic[i]) { "Not an NPY file" }
            val major = bytes[6].toInt() and 0xFF
            require(major == 1 || major == 2) { "Only NPY versions 1 and 2 are supported" }
            val headerStart: Int
            val headerLength: Int
            if (major == 1) {
                headerStart = 10
                headerLength = u16(bytes, 8)
            } else {
                headerStart = 12
                val length = u32(bytes, 8)
                require(length <= Int.MAX_VALUE.toLong()) { "NPY header is too large" }
                headerLength = length.toInt()
            }
            require(headerLength >= 0 && headerStart.toLong() + headerLength <= bytes.size) {
                "Truncated NPY header"
            }
            val header = String(bytes, headerStart, headerLength, Charsets.US_ASCII)
            val descr = requireMatch(DESCR_RE, header, "descr")
            val shapeMatch = SHAPE_RE.find(header) ?: throw IllegalArgumentException("NPY shape must be HxW")
            val width = shapeMatch.groupValues[2].toLong()
            val height = shapeMatch.groupValues[1].toLong()
            require(width in 1..Int.MAX_VALUE.toLong() && height in 1..Int.MAX_VALUE.toLong()) {
                "Invalid NPY dimensions"
            }
            val fortran = requireMatch(FORTRAN_RE, header, "fortran_order")
            require(fortran.equals("false", ignoreCase = true)) { "Fortran-order NPY is not supported" }
            val itemSize: Int
            val order: ByteOrder
            when (descr) {
                "<f4", "|f4", "=f4" -> { itemSize = 4; order = ByteOrder.LITTLE_ENDIAN }
                "<f8", "|f8", "=f8" -> { itemSize = 8; order = ByteOrder.LITTLE_ENDIAN }
                ">f4" -> { itemSize = 4; order = ByteOrder.BIG_ENDIAN }
                ">f8" -> { itemSize = 8; order = ByteOrder.BIG_ENDIAN }
                else -> throw IllegalArgumentException("Unsupported NPY dtype $descr; use float32 or float64")
            }
            val count = width * height
            require(count <= Int.MAX_VALUE.toLong()) { "NPY depth map is too large" }
            val dataStart = headerStart.toLong() + headerLength
            require(dataStart + count * itemSize <= bytes.size.toLong()) { "Truncated NPY payload" }
            val input = ByteBuffer.wrap(bytes).order(order)
            input.position(dataStart.toInt())
            val out = FloatArray(count.toInt())
            if (itemSize == 4) {
                for (i in out.indices) out[i] = input.float
            } else {
                for (i in out.indices) out[i] = input.double.toFloat()
            }
            return DepthMap(width.toInt(), height.toInt(), out)
        }

        private val DESCR_RE = Regex("""['"]descr['"]\s*:\s*['"]([^'"]+)['"]""")
        private val FORTRAN_RE = Regex("""['"]fortran_order['"]\s*:\s*(True|False|true|false)""")
        private val SHAPE_RE = Regex(
            """['"]shape['"]\s*:\s*\(\s*(\d+)\s*,\s*(\d+)\s*,?\s*\)""")

        private fun requireMatch(regex: Regex, text: String, name: String): String =
            regex.find(text)?.groupValues?.get(1)
                ?: throw IllegalArgumentException("NPY header has no valid $name")

        private fun u16(a: ByteArray, offset: Int): Int =
            (a[offset].toInt() and 0xFF) or ((a[offset + 1].toInt() and 0xFF) shl 8)

        private fun u32(a: ByteArray, offset: Int): Long {
            require(a.size >= offset + 4) { "Truncated NPY header" }
            return (0 until 4).fold(0L) { value, i ->
                value or ((a[offset + i].toLong() and 0xFFL) shl (8 * i))
            }
        }
    }
}

private fun checkedPixels(width: Int, height: Int): Int {
    require(width > 0 && height > 0) { "Depth dimensions must be positive" }
    val count = width.toLong() * height
    require(count <= Int.MAX_VALUE.toLong()) { "Depth map is too large" }
    return count.toInt()
}
