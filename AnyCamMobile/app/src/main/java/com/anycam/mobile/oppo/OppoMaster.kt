package com.anycam.mobile.oppo

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.BufferUnderflowException
import java.util.Locale
import java.util.zip.DataFormatException
import java.util.zip.Inflater
import kotlin.math.floor

internal const val OPPO_LMT_SIZE = 64
internal const val OPPO_GRID_SIZE = 16
internal const val OPPO_LMT_VALUES = 3 * OPPO_LMT_SIZE * OPPO_LMT_SIZE * OPPO_LMT_SIZE
internal const val OPPO_GRID_VALUES = 3 * OPPO_GRID_SIZE * OPPO_GRID_SIZE * OPPO_GRID_SIZE
internal const val X8U_MIDDLE = 0.591f

internal data class OppoCcmRegion(
    val luxLo: Float,
    val luxHi: Float,
    val cctLo: Float,
    val cctHi: Float,
    val matrix: FloatArray,
)

internal data class OppoRegionBound(val lo: Float, val hi: Float)

/** Parsed OPPO Master Mode v1 asset. LUT layout is [channel][b][g][r]. */
internal class OppoMaster(
    val cap: Float,
    val luxThreshold: Float,
    val ccmRegions: List<OppoCcmRegion>,
    val trigX: FloatArray,
    val trigY: FloatArray,
    val builtin: FloatArray,
    val tonecurve: FloatArray,
    val x9uSlots: Array<FloatArray>,
    val sc: Array<FloatArray>,
    val cwcm: Array<FloatArray>,
    val x8uSlots: Array<FloatArray>,
    val x7uSlots: Array<FloatArray>,
) {
    private val luxBounds: Array<OppoRegionBound> = ccmRegions
        .map { OppoRegionBound(it.luxLo, it.luxHi) }
        .distinct()
        .sortedWith(compareBy<OppoRegionBound> { it.lo }.thenBy { it.hi })
        .toTypedArray()
    private val cctBounds: Array<OppoRegionBound> = ccmRegions
        .map { OppoRegionBound(it.cctLo, it.cctHi) }
        .distinct()
        .sortedWith(compareBy<OppoRegionBound> { it.lo }.thenBy { it.hi })
        .toTypedArray()
    private val ccmGrid: Array<OppoCcmRegion>

    init {
        require(builtin.size == 65536 && tonecurve.size == 1024)
        require(x9uSlots.size == 6 && x8uSlots.size == 6 && x7uSlots.size == 6)
        require(sc.size == 9 && cwcm.size == 9)
        require(luxBounds.size * cctBounds.size == ccmRegions.size) {
            "OPPO CCM regions do not form a complete lux/CCT grid"
        }
        val grid = arrayOfNulls<OppoCcmRegion>(ccmRegions.size)
        for (region in ccmRegions) {
            val li = luxBounds.indexOf(OppoRegionBound(region.luxLo, region.luxHi))
            val ci = cctBounds.indexOf(OppoRegionBound(region.cctLo, region.cctHi))
            val at = li * cctBounds.size + ci
            require(grid[at] == null) { "Duplicate OPPO CCM region" }
            grid[at] = region
        }
        @Suppress("UNCHECKED_CAST")
        ccmGrid = grid as Array<OppoCcmRegion>
    }

    fun slotsFor(look: String): Array<FloatArray> = when (look.lowercase(Locale.ROOT)) {
        "x9u" -> x9uSlots
        "x8u" -> x8uSlots
        "x7u" -> x7uSlots
        else -> throw IllegalArgumentException("OPPO look must be x9u, x8u, or x7u: $look")
    }

    /** Disjoint Chromatix trigger-region interpolation in lux and CCT. */
    fun interpolateCcm(lux: Float, cct: Float, out: FloatArray = FloatArray(9)): FloatArray {
        require(out.size == 9)
        out.fill(0f)
        val li = IntArray(2)
        val ci = IntArray(2)
        val lw = FloatArray(2)
        val cw = FloatArray(2)
        val ln = regionWeights(lux, luxBounds, li, lw)
        val cn = regionWeights(cct, cctBounds, ci, cw)
        for (l in 0 until ln) {
            for (c in 0 until cn) {
                val weight = lw[l] * cw[c]
                val matrix = ccmGrid[li[l] * cctBounds.size + ci[c]].matrix
                for (k in 0 until 9) out[k] += matrix[k] * weight
            }
        }
        return out
    }
}

/** Weights for at most two adjacent, disjoint trigger regions. */
internal fun regionWeights(
    value: Float,
    bounds: Array<OppoRegionBound>,
    indices: IntArray,
    weights: FloatArray,
): Int {
    if (value <= bounds[0].hi) {
        indices[0] = 0; weights[0] = 1f
        return 1
    }
    val last = bounds.lastIndex
    if (value >= bounds[last].lo) {
        indices[0] = last; weights[0] = 1f
        return 1
    }
    for (i in bounds.indices) {
        val bound = bounds[i]
        if (value >= bound.lo && value <= bound.hi) {
            indices[0] = i; weights[0] = 1f
            return 1
        }
        if (i < last && value > bound.hi && value < bounds[i + 1].lo) {
            val w = (value - bound.hi) / (bounds[i + 1].lo - bound.hi)
            indices[0] = i; weights[0] = 1f - w
            indices[1] = i + 1; weights[1] = w
            return 2
        }
    }
    indices[0] = last; weights[0] = 1f
    return 1
}

/** TriggerBIN 2x3 bilinear weights from AEC luma and bright/dark ratio. */
internal fun triggerLmtWeights(
    avgLuma: Float,
    ratio: Float,
    trigX: FloatArray,
    trigY: FloatArray,
    out: FloatArray = FloatArray(6),
): FloatArray {
    require(out.size == 6 && trigX.size == 2 && trigY.size == 4)
    out.fill(0f)
    val x = avgLuma * 10f + 0.5f
    val y = ratio * 10f + 0.5f
    val wx = ((x - trigX[0]) / (trigX[1] - trigX[0])).coerceIn(0f, 1f)
    val wy = when {
        y <= trigY[0] -> 0f
        y < trigY[1] -> (y - trigY[0]) / (trigY[1] - trigY[0])
        y <= trigY[2] -> 1f
        y < trigY[3] -> 1f + (y - trigY[2]) / (trigY[3] - trigY[2])
        else -> 2f
    }
    val c0 = minOf(floor(wy).toInt(), 1)
    val fc = wy - c0
    out[c0] = (1f - wx) * (1f - fc)
    out[c0 + 1] = (1f - wx) * fc
    out[3 + c0] = wx * (1f - fc)
    out[3 + c0 + 1] = wx * fc
    return out
}

/** Trilinear, align-corners lookup into a planar [3][size][size][size] LUT. */
internal fun sampleTrilinear(
    lut: FloatArray,
    size: Int,
    r: Float,
    g: Float,
    b: Float,
    out: FloatArray,
) {
    require(out.size >= 3 && lut.size == 3 * size * size * size)
    val rp = r.coerceIn(0f, 1f) * (size - 1)
    val gp = g.coerceIn(0f, 1f) * (size - 1)
    val bp = b.coerceIn(0f, 1f) * (size - 1)
    val r0 = rp.toInt()
    val g0 = gp.toInt()
    val b0 = bp.toInt()
    val r1 = minOf(r0 + 1, size - 1)
    val g1 = minOf(g0 + 1, size - 1)
    val b1 = minOf(b0 + 1, size - 1)
    val fr = rp - r0
    val fg = gp - g0
    val fb = bp - b0
    val plane = size * size * size
    val stride = size * size

    for (c in 0 until 3) {
        val base = c * plane
        val i000 = base + b0 * stride + g0 * size + r0
        val i001 = base + b0 * stride + g0 * size + r1
        val i010 = base + b0 * stride + g1 * size + r0
        val i011 = base + b0 * stride + g1 * size + r1
        val i100 = base + b1 * stride + g0 * size + r0
        val i101 = base + b1 * stride + g0 * size + r1
        val i110 = base + b1 * stride + g1 * size + r0
        val i111 = base + b1 * stride + g1 * size + r1
        val v00 = lut[i000] + (lut[i001] - lut[i000]) * fr
        val v01 = lut[i010] + (lut[i011] - lut[i010]) * fr
        val v10 = lut[i100] + (lut[i101] - lut[i100]) * fr
        val v11 = lut[i110] + (lut[i111] - lut[i110]) * fr
        val v0 = v00 + (v01 - v00) * fg
        val v1 = v10 + (v11 - v10) * fg
        out[c] = v0 + (v1 - v0) * fb
    }
}

internal object OppoMasterDecoder {
    private const val EXPECTED_RAW_SIZE = 18_010_112

    fun decode(bytes: ByteArray): OppoMaster {
        try {
            return decodeChecked(bytes)
        } catch (e: BufferUnderflowException) {
            throw IllegalArgumentException("Truncated OPPO Master look", e)
        }
    }

    private fun decodeChecked(bytes: ByteArray): OppoMaster {
        require(bytes.size >= 32) { "Truncated OPPO Master header" }
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(8)
        bb.get(magic)
        require(String(magic, Charsets.US_ASCII) == "OPMMLOOK") { "Invalid OPPO look magic" }
        val version = bb.int
        val kind = bb.int
        require(version == 1 && kind == 99) {
            "Unsupported OPPO look header version=$version, kind=$kind"
        }
        val cap = bb.float
        val luxThreshold = bb.float
        require(cap.isFinite() && cap > 0f && luxThreshold.isFinite())
        val count = bb.int
        require(count > 0 && count <= (bytes.size - bb.position()) / 52) {
            "Invalid OPPO CCM count: $count"
        }
        val regions = ArrayList<OppoCcmRegion>(count)
        repeat(count) {
            val luxLo = bb.float
            val luxHi = bb.float
            val cctLo = bb.float
            val cctHi = bb.float
            val matrix = FloatArray(9)
            for (i in 0 until 9) matrix[i] = bb.float
            require(luxLo.isFinite() && luxHi.isFinite() && cctLo.isFinite() && cctHi.isFinite())
            require(luxLo <= luxHi && cctLo <= cctHi) { "Invalid OPPO CCM trigger region" }
            require(matrix.all { it.isFinite() }) { "Non-finite OPPO CCM" }
            regions.add(OppoCcmRegion(luxLo, luxHi, cctLo, cctHi, matrix))
        }
        val trigX = FloatArray(2) { bb.float }
        val trigY = FloatArray(4) { bb.float }
        require(trigX.all { it.isFinite() } && trigY.all { it.isFinite() })
        require(trigX[1] > trigX[0])
        for (i in 1 until 4) require(trigY[i] > trigY[i - 1]) { "Invalid TriggerBIN Y nodes" }
        val rawLength = bb.int
        val compressedLength = bb.int
        require(rawLength == EXPECTED_RAW_SIZE) { "Unexpected OPPO payload length: $rawLength" }
        require(compressedLength > 0 && bb.position() + compressedLength == bytes.size) {
            "Corrupt OPPO compressed payload size"
        }
        val raw = inflate(bytes, bb.position(), compressedLength, rawLength)
        val data = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val builtin = FloatArray(65536) { data.float }
        val tonecurve = FloatArray(1024) { data.float }
        require(builtin.all { it.isFinite() } && tonecurve.all { it.isFinite() }) {
            "Non-finite ProProc table"
        }
        val x9u = Array(6) { readHalfLut(data, OPPO_LMT_VALUES) }
        val sc = Array(9) { readHalfLut(data, OPPO_GRID_VALUES) }
        val cwcm = Array(9) { readHalfLut(data, OPPO_GRID_VALUES) }
        val x8u = mapX8uSlots(Array(4) { readHalfLut(data, OPPO_LMT_VALUES) })
        val x7 = readHalfLut(data, OPPO_LMT_VALUES)
        // All six X7U selectors address the same LUT; no six-fold memory copy is needed.
        val x7u = Array(6) { x7 }
        require(!data.hasRemaining()) { "Unexpected trailing OPPO payload bytes" }
        return OppoMaster(
            cap, luxThreshold, regions, trigX, trigY, builtin, tonecurve,
            x9u, sc, cwcm, x8u, x7u,
        )
    }

    private fun inflate(bytes: ByteArray, offset: Int, length: Int, rawLength: Int): ByteArray {
        val raw = ByteArray(rawLength)
        val inflater = Inflater()
        try {
            inflater.setInput(bytes, offset, length)
            var at = 0
            while (at < rawLength) {
                val n = inflater.inflate(raw, at, rawLength - at)
                if (n > 0) {
                    at += n
                } else if (inflater.finished()) {
                    break
                } else if (inflater.needsInput() || inflater.needsDictionary() || n == 0) {
                    throw IllegalArgumentException("Truncated or invalid OPPO zlib payload")
                }
            }
            require(at == rawLength && inflater.finished() && inflater.remaining == 0) {
                "Corrupt OPPO zlib payload length"
            }
            return raw
        } catch (e: DataFormatException) {
            throw IllegalArgumentException("Invalid OPPO zlib payload", e)
        } finally {
            inflater.end()
        }
    }

    private fun readHalfLut(data: ByteBuffer, size: Int): FloatArray {
        require(data.remaining() >= size * 2) { "Truncated OPPO LUT" }
        val result = FloatArray(size)
        for (i in 0 until size) {
            val value = halfToFloat(data.short.toInt() and 0xFFFF)
            require(value.isFinite()) { "Non-finite OPPO half-float LUT value" }
            result[i] = value
        }
        return result
    }

    private fun mapX8uSlots(x8: Array<FloatArray>): Array<FloatArray> {
        val slots = arrayOfNulls<FloatArray>(6)
        for (e in 0 until 2) {
            val cool = x8[2 * e]
            val warm = x8[2 * e + 1]
            val middle = FloatArray(cool.size)
            for (i in middle.indices) {
                middle[i] = (1f - X8U_MIDDLE) * cool[i] + X8U_MIDDLE * warm[i]
            }
            slots[3 * e] = cool
            slots[3 * e + 1] = middle
            slots[3 * e + 2] = warm
        }
        @Suppress("UNCHECKED_CAST")
        return slots as Array<FloatArray>
    }

    private fun halfToFloat(h: Int): Float {
        val sign = (h and 0x8000) shl 16
        val exponent = (h ushr 10) and 0x1F
        val fraction = h and 0x03FF
        val bits = when (exponent) {
            0 -> {
                if (fraction == 0) {
                    sign
                } else {
                    var f = fraction
                    var e = -14
                    while ((f and 0x0400) == 0) {
                        f = f shl 1
                        e -= 1
                    }
                    f = f and 0x03FF
                    sign or ((e + 127) shl 23) or (f shl 13)
                }
            }
            31 -> sign or 0x7F800000 or (fraction shl 13)
            else -> sign or ((exponent - 15 + 127) shl 23) or (fraction shl 13)
        }
        return Float.fromBits(bits)
    }
}
