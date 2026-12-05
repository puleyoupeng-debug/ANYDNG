package com.anycam.mobile.oppo

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Inflater

/**
 * Decodes `oppo_master.bin` into an [OppoMaster]. Pure JVM (no Android) so the
 * decoder is unit-testable against the real asset on the host JVM.
 *
 * Layout is taken verbatim from `anycam/engines/oppo.py::decode_oppo_bin`.
 */
object OppoMasterDecoder {

    private const val MAGIC = "OPMMLOOK"
    private const val VERSION = 1
    private const val KIND = 99

    private const val ACR3_GREY_IN = 0.0941414f
    private const val X9U_BASELINE_EV = 2.0f

    fun decode(bytes: ByteArray): OppoMaster {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

        // ---- header ----
        val magicBytes = ByteArray(8)
        buf.get(magicBytes)
        require(String(magicBytes) == MAGIC) { "bad magic: ${String(magicBytes)}" }
        val version = buf.int
        val kind = buf.int
        require(version == VERSION && kind == KIND) { "bad header ver=$version kind=$kind" }

        val cap = buf.float
        val luxThr = buf.float
        val nCcm = buf.int

        val ccmRegions = ArrayList<CcmRegion>(nCcm)
        repeat(nCcm) {
            val luxLo = buf.float
            val luxHi = buf.float
            val cctLo = buf.float
            val cctHi = buf.float
            val matrix = FloatArray(9) { buf.float }
            ccmRegions.add(CcmRegion(luxLo, luxHi, cctLo, cctHi, matrix))
        }

        val trigX = FloatArray(2) { buf.float }
        val trigY = FloatArray(4) { buf.float }

        val rawLen = buf.int
        val zLen = buf.int
        val compressedStart = buf.position()
        require(compressedStart + zLen == bytes.size) {
            "payload size mismatch: pos=$compressedStart zLen=$zLen total=${bytes.size}"
        }

        // ---- zlib payload ----
        val raw = ByteArray(rawLen)
        val inflater = Inflater()
        inflater.setInput(bytes, compressedStart, zLen)
        val got = inflater.inflate(raw)
        inflater.end()
        require(got == rawLen) { "inflated $got != $rawLen" }

        val r = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)

        // builtin : 65536 x float32
        val builtin = FloatArray(OppoMaster.BUILTIN_SIZE) { r.float }
        // tonecurve : 1024 x float32
        val tonecurve = FloatArray(OppoMaster.TONECURVE_SIZE) { r.float }
        // lmt / sc / cwcm / x8u / x7u : float16 blocks
        val lmt = readFloat16(r, OppoMaster.N_LMT)
        val sc = readFloat16(r, OppoMaster.N_SC)
        val cwcm = readFloat16(r, OppoMaster.N_SC)
        val x8u = readFloat16(r, OppoMaster.N_X8)
        val x7u = readFloat16(r, OppoMaster.N_X7)

        require(r.position() == rawLen) { "raw trailing bytes: pos=${r.position()} len=$rawLen" }

        // grey reference (matches oppo.py: grey_lin = ACR3_GREY_IN * 2^-X9U_BASELINE_EV,
        // grey_code = np.interp(grey_lin, linspace(0,1,65536), builtin)).
        val greyLin = ACR3_GREY_IN * Math.pow(2.0, (-X9U_BASELINE_EV).toDouble()).toFloat()
        val greyCode = interpLut(builtin, greyLin)

        return OppoMaster(
            cap = cap,
            luxThr = luxThr,
            greyLin = greyLin,
            greyCode = greyCode,
            ccmRegions = ccmRegions,
            trigX = trigX,
            trigY = trigY,
            builtin = builtin,
            tonecurve = tonecurve,
            lmt = lmt,
            sc = sc,
            cwcm = cwcm,
            x8u = x8u,
            x7u = x7u,
        )
    }

    /** np.interp(x, [0..1]/65535, table) — linear interpolation of a uniform 65536-sample table. */
    private fun interpLut(table: FloatArray, x: Float): Float {
        if (x <= 0f) return table[0]
        if (x >= 1f) return table[table.size - 1]
        val pos = x * (table.size - 1).toFloat()
        val i0 = pos.toInt()
        val i1 = (i0 + 1).coerceAtMost(table.size - 1)
        val f = pos - i0
        return table[i0] * (1f - f) + table[i1] * f
    }

    private fun readFloat16(buf: ByteBuffer, count: Int): FloatArray {
        val out = FloatArray(count)
        for (i in 0 until count) {
            val h = buf.short.toInt() and 0xFFFF
            out[i] = halfToFloat(h)
        }
        return out
    }

    /** IEEE 754 binary16 -> float. Pure Kotlin so it works on the host JVM too. */
    internal fun halfToFloat(h: Int): Float {
        val s = (h ushr 15) and 0x1
        val e = (h ushr 10) and 0x1F
        val m = h and 0x3FF
        val out = when {
            e == 0 -> if (m == 0) 0f else m.toFloat() * 5.960464477539063e-8f
            e == 31 -> if (m == 0) Float.POSITIVE_INFINITY else Float.NaN
            else -> {
                val mantissa = 1f + m.toFloat() / 1024f
                mantissa * Math.pow(2.0, (e - 15).toDouble()).toFloat()
            }
        }
        return if (s == 0) out else -out
    }
}
