package com.anycam.mobile.bokeh

import kotlin.math.min

/**
 * Metric depth map in metres, row-major (`values[y * width + x]`).
 *
 * Faithful data-side companion of the upstream `anycam/core/depth.py` stage: the renderer only
 * consumes a metres map, so this class carries the interchange formats (a flat plane, an 8-bit
 * grey preview, and a `.npy` dump from the depth model) plus a bilinear resampler to the working
 * resolution.
 */
class DepthMap(val width: Int, val height: Int, val values: FloatArray) {

    init {
        require(width > 0 && height > 0) { "DepthMap dimensions must be positive: $width x $height" }
        require(values.size == width * height) {
            "DepthMap values length ${values.size} != width*height ${width * height}"
        }
    }

    /** Bilinear resample (clamp-to-edge) to a new size; C-order row-major output. */
    fun resample(newWidth: Int, newHeight: Int): DepthMap {
        require(newWidth > 0 && newHeight > 0) { "resample dimensions must be positive" }
        if (newWidth == width && newHeight == height) return this
        val out = FloatArray(newWidth * newHeight)
        val sx = if (newWidth > 1) (width - 1).toDouble() / (newWidth - 1) else 0.0
        val sy = if (newHeight > 1) (height - 1).toDouble() / (newHeight - 1) else 0.0
        for (y in 0 until newHeight) {
            val fy = y * sy
            val y0 = fy.toInt().coerceIn(0, height - 1)
            val y1 = min(y0 + 1, height - 1)
            val wy = (fy - y0).toFloat()
            for (x in 0 until newWidth) {
                val fx = x * sx
                val x0 = fx.toInt().coerceIn(0, width - 1)
                val x1 = min(x0 + 1, width - 1)
                val wx = (fx - x0).toFloat()
                val v00 = values[y0 * width + x0]
                val v01 = values[y0 * width + x1]
                val v10 = values[y1 * width + x0]
                val v11 = values[y1 * width + x1]
                val top = v00 * (1f - wx) + v01 * wx
                val bot = v10 * (1f - wx) + v11 * wx
                out[y * newWidth + x] = top * (1f - wy) + bot * wy
            }
        }
        return DepthMap(newWidth, newHeight, out)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DepthMap) return false
        return width == other.width && height == other.height && values.contentEquals(other.values)
    }

    override fun hashCode(): Int = (width * 31 + height) * 31 + values.contentHashCode()

    companion object {
        /** A flat plane: every pixel at the same metric distance. */
        fun plane(width: Int, height: Int, value: Float = 1f): DepthMap {
            require(width > 0 && height > 0) { "plane dimensions must be positive" }
            return DepthMap(width, height, FloatArray(width * height) { value })
        }

        /**
         * Metric depth from an 8-bit grey map. `gray` holds `width*height` bytes in row-major
         * order; byte 0 maps to [nearM] (closest), 255 to [farM] (farthest), linearly, matching
         * the model's normalized disparity inversion used by the upstream preview.
         */
        fun fromGray8(
            gray: ByteArray,
            width: Int,
            height: Int,
            nearM: Float = 0.1f,
            farM: Float = 20f,
        ): DepthMap {
            require(width > 0 && height > 0) { "fromGray8 dimensions must be positive" }
            require(gray.size == width * height) {
                "fromGray8 gray length ${gray.size} != width*height ${width * height}"
            }
            require(farM > nearM) { "fromGray8 farM ($farM) must be > nearM ($nearM)" }
            val values = FloatArray(gray.size) { i ->
                val v = gray[i].toInt() and 0xFF
                nearM + (farM - nearM) * (v / 255f)
            }
            return DepthMap(width, height, values)
        }

        private val NPY_MAGIC = byteArrayOf(0x93.toByte(), 0x4E, 0x55, 0x4D, 0x50, 0x59)

        /**
         * Parse an NPY v1/v2 file into a metric depth map. Only 2-D C-order float32/float64 arrays
         * are accepted (little- or big-endian); Fortran order and any other dtype/shape are
         * rejected with [IllegalArgumentException], exactly as the model would refuse them.
         */
        fun readNpy(bytes: ByteArray): DepthMap {
            require(bytes.size >= NPY_MAGIC.size + 2) { "NPY too short: ${bytes.size} bytes" }
            for (i in NPY_MAGIC.indices) {
                require(bytes[i] == NPY_MAGIC[i]) { "bad NPY magic at byte $i" }
            }
            val major = bytes[6].toInt() and 0xFF
            val minor = bytes[7].toInt() and 0xFF
            val headerLen: Int
            var dataOff: Int
            when (major) {
                1 -> {
                    require(bytes.size >= 10) { "NPY v1 header length missing" }
                    headerLen = (bytes[8].toInt() and 0xFF) or ((bytes[9].toInt() and 0xFF) shl 8)
                    dataOff = 10
                }
                2 -> {
                    require(bytes.size >= 12) { "NPY v2 header length missing" }
                    headerLen = (bytes[8].toInt() and 0xFF) or
                        ((bytes[9].toInt() and 0xFF) shl 8) or
                        ((bytes[10].toInt() and 0xFF) shl 16) or
                        ((bytes[11].toInt() and 0xFF) shl 24)
                    dataOff = 12
                }
                else -> throw IllegalArgumentException("unsupported NPY major version $major")
            }
            @Suppress("UNUSED_VARIABLE") val minorChecked = minor // any minor within the major is accepted
            require(headerLen > 0 && dataOff + headerLen <= bytes.size) {
                "NPY header length $headerLen overruns buffer (size ${bytes.size})"
            }
            val header = String(bytes, dataOff, headerLen, Charsets.US_ASCII)
            dataOff += headerLen
            val descr = npyStr(header, "descr")
                ?: throw IllegalArgumentException("NPY header missing 'descr': $header")
            val fortran = npyBool(header, "fortran_order")
                ?: throw IllegalArgumentException("NPY header missing 'fortran_order': $header")
            if (fortran) throw IllegalArgumentException("Fortran-order NPY not supported (C-order required)")
            val shape = npyShape(header)
                ?: throw IllegalArgumentException("NPY header missing/invalid 'shape': $header")
            require(shape.size == 2) { "NPY shape must be 2-D, got ${shape.size}-D: $header" }
            val (height, width) = shape
            require(width > 0 && height > 0) { "NPY shape must be positive: $header" }
            val (bigEndian, isDouble) = parseDescr(descr)
            val count = width * height
            val elemBytes = if (isDouble) 8 else 4
            require(bytes.size - dataOff >= count * elemBytes) {
                "NPY data too short: need ${count * elemBytes} bytes, have ${bytes.size - dataOff}"
            }
            val values = FloatArray(count)
            if (isDouble) {
                var p = dataOff
                if (bigEndian) {
                    for (i in 0 until count) {
                        val bits = ((bytes[p].toLong() and 0xFF) shl 56) or
                            ((bytes[p + 1].toLong() and 0xFF) shl 48) or
                            ((bytes[p + 2].toLong() and 0xFF) shl 40) or
                            ((bytes[p + 3].toLong() and 0xFF) shl 32) or
                            ((bytes[p + 4].toLong() and 0xFF) shl 24) or
                            ((bytes[p + 5].toLong() and 0xFF) shl 16) or
                            ((bytes[p + 6].toLong() and 0xFF) shl 8) or
                            (bytes[p + 7].toLong() and 0xFF)
                        values[i] = java.lang.Double.longBitsToDouble(bits).toFloat()
                        p += 8
                    }
                } else {
                    for (i in 0 until count) {
                        val bits = (bytes[p].toLong() and 0xFF) or
                            ((bytes[p + 1].toLong() and 0xFF) shl 8) or
                            ((bytes[p + 2].toLong() and 0xFF) shl 16) or
                            ((bytes[p + 3].toLong() and 0xFF) shl 24) or
                            ((bytes[p + 4].toLong() and 0xFF) shl 32) or
                            ((bytes[p + 5].toLong() and 0xFF) shl 40) or
                            ((bytes[p + 6].toLong() and 0xFF) shl 48) or
                            ((bytes[p + 7].toLong() and 0xFF) shl 56)
                        values[i] = java.lang.Double.longBitsToDouble(bits).toFloat()
                        p += 8
                    }
                }
            } else {
                var p = dataOff
                if (bigEndian) {
                    for (i in 0 until count) {
                        val bits = ((bytes[p].toInt() and 0xFF) shl 24) or
                            ((bytes[p + 1].toInt() and 0xFF) shl 16) or
                            ((bytes[p + 2].toInt() and 0xFF) shl 8) or
                            (bytes[p + 3].toInt() and 0xFF)
                        values[i] = java.lang.Float.intBitsToFloat(bits)
                        p += 4
                    }
                } else {
                    for (i in 0 until count) {
                        val bits = (bytes[p].toInt() and 0xFF) or
                            ((bytes[p + 1].toInt() and 0xFF) shl 8) or
                            ((bytes[p + 2].toInt() and 0xFF) shl 16) or
                            ((bytes[p + 3].toInt() and 0xFF) shl 24)
                        values[i] = java.lang.Float.intBitsToFloat(bits)
                        p += 4
                    }
                }
            }
            return DepthMap(width, height, values)
        }

        /** Serialize this map to a little-endian float32 C-order NPY v1 buffer (round-trip helper). */
        fun toNpy(map: DepthMap): ByteArray {
            val descr = "<f4"
            val header = "{'descr': '$descr', 'fortran_order': False, 'shape': (${map.height}, ${map.width}), }"
            // magic(6) + version(2) + len(2) + header, padded so the data starts on a 64-byte boundary
            val prefix = 10
            val pad = ((64 - (prefix + header.length + 1) % 64) % 64)
            val headerLine = header + " ".repeat(pad) + "\n"
            val out = ByteArray(prefix + headerLine.length + map.values.size * 4)
            NPY_MAGIC.copyInto(out, 0)
            out[6] = 1
            out[7] = 0
            val hl = headerLine.length
            out[8] = (hl and 0xFF).toByte()
            out[9] = ((hl shr 8) and 0xFF).toByte()
            val hb = headerLine.toByteArray(Charsets.US_ASCII)
            hb.copyInto(out, prefix)
            var p = prefix + hb.size
            for (v in map.values) {
                val bits = java.lang.Float.floatToIntBits(v)
                out[p++] = (bits and 0xFF).toByte()
                out[p++] = ((bits shr 8) and 0xFF).toByte()
                out[p++] = ((bits shr 16) and 0xFF).toByte()
                out[p++] = ((bits shr 24) and 0xFF).toByte()
            }
            return out
        }

        // ---- NPY header parsing helpers ----

        private fun npyStr(header: String, key: String): String? {
            val idx = header.indexOf("'$key'")
            if (idx < 0) return null
            val colon = header.indexOf(':', idx)
            if (colon < 0) return null
            val q1 = header.indexOf('\'', colon + 1)
            if (q1 < 0) return null
            val q2 = header.indexOf('\'', q1 + 1)
            if (q2 < 0) return null
            return header.substring(q1 + 1, q2)
        }

        private fun npyBool(header: String, key: String): Boolean? {
            val idx = header.indexOf("'$key'")
            if (idx < 0) return null
            val colon = header.indexOf(':', idx)
            if (colon < 0) return null
            val rest = header.substring(colon + 1).trimStart()
            return when {
                rest.startsWith("True") -> true
                rest.startsWith("False") -> false
                else -> null
            }
        }

        private fun npyShape(header: String): IntArray? {
            val idx = header.indexOf("'shape'")
            if (idx < 0) return null
            val open = header.indexOf('(', idx)
            if (open < 0) return null
            val close = header.indexOf(')', open)
            if (close < 0) return null
            val body = header.substring(open + 1, close).trim()
            if (body.isEmpty()) return null
            val parts = body.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.isEmpty()) return null
            return IntArray(parts.size) { parts[it].toInt() }
        }

        /** Returns (bigEndian, isDouble) for a numpy descr like `<f4`, `>f8`, `|f4`, `=f8`. */
        private fun parseDescr(descr: String): Pair<Boolean, Boolean> {
            val d = descr.trim()
            if (d.isEmpty()) throw IllegalArgumentException("empty NPY descr")
            val endian = d[0]
            val bigEndian = when (endian) {
                '>' -> true
                '<', '|', '=' -> false
                else -> throw IllegalArgumentException("unsupported NPY endian in '$descr'")
            }
            val rest = if (endian == '>' || endian == '<' || endian == '|' || endian == '=') d.substring(1) else d
            val isDouble = when (rest) {
                "f8" -> true
                "f4" -> false
                else -> throw IllegalArgumentException("unsupported NPY dtype '$descr' (only f4/f8)")
            }
            return bigEndian to isDouble
        }
    }
}
