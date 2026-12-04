package com.anycam.studio.color

import android.content.Context
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Bundled camera-profile index built from Adobe "Standard Linear" DCP files.
 *
 * Each entry stores a precomputed camera-RGB -> linear-sRGB 3x3 matrix (row-major),
 * so a RAW whose file has no usable DNG colour matrices (non-DNG formats, or DNGs
 * missing ForwardMatrix/ColorMatrix) can still be rendered with the right colour
 * science, picked automatically from the camera make/model reported by the decoder.
 *
 * Asset format (little-endian): "ACDP1", u32 count, then per entry:
 *   u16 nameLength, name (UTF-8), 9 x f32 matrix.
 */
object DcpProfiles {

    data class Entry(val name: String, val matrix: FloatArray)

    @Volatile
    private var entries: List<Entry>? = null

    fun ensureLoaded(context: Context) {
        if (entries == null) {
            synchronized(this) {
                if (entries == null) entries = load(context)
            }
        }
    }

    val count: Int
        get() = entries?.size ?: 0

    private fun load(context: Context): List<Entry> {
        val bytes = context.assets.open("dcp/profiles.bin").use { it.readBytes() }
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(5)
        bb.get(magic)
        require(String(magic, Charsets.US_ASCII) == "ACDP1") { "Invalid DCP asset" }
        val n = bb.int
        val list = ArrayList<Entry>(n)
        repeat(n) {
            val len = bb.short.toInt() and 0xFFFF
            val nameBytes = ByteArray(len)
            bb.get(nameBytes)
            val m = FloatArray(9)
            for (i in 0 until 9) m[i] = bb.float
            list.add(Entry(String(nameBytes, Charsets.UTF_8), m))
        }
        return list
    }

    /**
     * Picks the most specific profile for [make]/[model].
     *
     * Model strings from DNGs often carry a trailing codename ("Xiaomi 15 Ultra/25019PNF3C"),
     * and profile names carry a lens suffix ("... Rear Wide Camera"), so matching is done
     * on normalised prefixes and ties are broken in favour of the main (wide) camera.
     */
    fun match(context: Context, make: String?, model: String?): Entry? {
        if (model.isNullOrBlank()) return null
        ensureLoaded(context)
        val all = entries ?: return null

        val modelBase = model.substringBefore('/').trim()
        val keys = withMarkVariants(
            listOf(
                clean("${make.orEmpty()} $modelBase"),
                clean(modelBase),
                clean(model),
            ).filter { it.length >= 6 }
        )

        var best: Entry? = null
        var bestScore = 0
        var bestRank = -1
        for (e in all) {
            val p = clean(e.name)
            var score = 0
            for (k in keys) {
                val s = when {
                    p == k -> 900 + k.length
                    p.startsWith(k) -> 500 + k.length
                    k.startsWith(p) -> 400 + p.length
                    else -> 0
                }
                if (s > score) score = s
            }
            if (score == 0) continue
            val rank = lensRank(e.name)
            if (score > bestScore || (score == bestScore && rank > bestRank)) {
                best = e
                bestScore = score
                bestRank = rank
            }
        }
        return best
    }

    private val MARK_SHORT = Regex("m([2-6])")

    /**
     * Canon writes "EOS R6m2" in metadata while profiles say "EOS R6 Mark II".
     * Add the spelled-out variant so both conventions match.
     */
    private fun withMarkVariants(keys: List<String>): List<String> {
        val out = LinkedHashSet<String>()
        for (k in keys) {
            out.add(k)
            out.add(
                MARK_SHORT.replace(k) { m ->
                    "mark" + when (m.groupValues[1]) {
                        "2" -> "ii"
                        "3" -> "iii"
                        "4" -> "iv"
                        "5" -> "v"
                        else -> "vi"
                    }
                }
            )
        }
        return out.filter { it.length >= 6 }
    }

    private fun lensRank(name: String): Int {
        val n = name.lowercase()
        return when {
            n.contains("rear wide") || n.contains("back camera") -> 3
            n.contains("wide") && !n.contains("ultrawide") -> 2
            n.contains("ultrawide") || n.contains("ultra wide") -> 1
            else -> 0
        }
    }

    private fun clean(s: String): String =
        buildString(s.length) {
            for (c in s.lowercase()) if (c.isLetterOrDigit()) append(c)
        }
}
