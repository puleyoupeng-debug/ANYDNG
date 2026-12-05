package com.anycam.mobile.bokeh

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Aperture character: what a point of light looks like out of focus. */
enum class BokehLook(val label: String) {
    CLEAN("圆润·均匀圆盘"),
    CREAMY("奶油·变迹柔化"),
    SOAP("肥皂泡·细亮边"),
    NISEN("二线性·宽亮环"),
    CATEYE("猫眼·口径蚀"),
    ONION("洋葱圈·非球面波纹"),
    BLADES("叶片·七叶光圈"),
}

/**
 * Bokeh stage options. All fields are no-op defaults: [CLEAN] at 50 mm f/1.4, autofocus, the photo's
 * own perspective, and a 768 px working long side (the renderer up-samples the in-focus detail back).
 */
data class BokehOptions(
    val look: BokehLook = BokehLook.CLEAN,
    val focalMm: Float = 50f,
    val fNumber: Float = 1.4f,
    val focusM: Float? = null,
    val photoFocalMm: Float? = null,
    val workLong: Int = 768,
)

/**
 * Progressive depth-of-field bokeh in scene-linear light.
 *
 * Pure-JVM port of the upstream `anycam/core/bokeh.py` renderer (the algorithm's source of truth):
 * a thin-lens signed circle of confusion, a fixed sequence of radius layers with every pixel shared
 * between its two nearest layers by triangular weights, physical aperture kernels, area-integrated
 * downsampling to a working resolution, and a near-to-far composite where pieces of one surface add
 * their coverage and separate objects multiply by transmittance. GPU-only machinery (real-lens ray
 * tracing, the hidden "behind" surface march, clipped-highlight energy reconstruction) is out of scope
 * for the mobile CPU port; the optics, the layer rule and the compositing constants are kept exact.
 */
object BokehEngine {

    // ---- aperture characters (LOOKS, minus the four prescription-traced lenses) ----
    private data class LookParams(
        val sa3: Float = 0f,        // 3rd-order over-corrected spherical aberration: mm on the sensor at the pupil edge of a 50 mm f/1.4
        val sa5: Float = 0f,        // 5th-order: only the outer rays, a thin bright rim
        val apod: Float = 0f,       // apodisation: absorption of the grey filter at the pupil edge, exp(-apod * rho^2)
        val ring: Float = 0f,       // onion rings: contrast of the ripple at a spot radius of 60 px
        val ringN: Int = 8,         // number of ripples across the radius
        val cat: Float = 0.4f,      // optical vignetting: lemon-shaped spots towards the frame corner
        val blades: Int = 0,        // iris blade count (0 = circle)
        val roundness: Float = 0.6f,// 0 = straight blade edges, 1 = circle
        val boost: Float = 8f,      // energy put into clipped highlight spots before blurring (unused in the CPU port)
        val fine: Float = 20f,      // smallest reduced radius (px) a large layer is blurred at
    )

    private val LOOK_PARAMS: Map<BokehLook, LookParams> = mapOf(
        BokehLook.CLEAN to LookParams(cat = 0.4f),
        BokehLook.CREAMY to LookParams(apod = 2.09f, cat = 0.4f, boost = 6.0f),
        BokehLook.SOAP to LookParams(sa5 = 0.085f, cat = 0.4f, boost = 10.0f),
        BokehLook.NISEN to LookParams(sa3 = 0.14f, cat = 0.4f, boost = 9.0f),
        BokehLook.CATEYE to LookParams(cat = 0.9f, boost = 8.0f),
        BokehLook.ONION to LookParams(ring = 0.22f, ringN = 6, cat = 0.4f, boost = 8.0f, fine = 28.0f),
        BokehLook.BLADES to LookParams(blades = 7, roundness = 0.15f, cat = 0.35f, boost = 8.0f, fine = 32.0f),
    )

    private val FNUM_RANGE = 0.7f to 22.0f

    // Radius of the largest layer, in px at a 3072 px working long side (LAYER_CENTERS[-1]).
    private const val LAYER_MAX = 242.0
    private const val DOF_BASE = 1.4        // px at 3072: sub-pixel-ish blur counts as in focus
    private const val SENSOR_LONG_MM = 36.0 // full-frame long side

    // LAYER_CENTERS from upstream: 0 .. 242 px at a 3072 px working long side.
    private val LAYER_CENTERS = doubleArrayOf(
        0.0, 0.8, 1.7, 2.9, 4.4, 6.3, 8.7, 11.7, 15.3, 19.7, 25.0, 31.5,
        39.0, 48.0, 59.0, 72.0, 88.0, 107.0, 131.0, 160.0, 196.0, 242.0,
    )

    private const val DIRECT_MAX = 6.0    // radius up to which a layer is convolved directly at full working resolution
    private const val CELLS_MIN = 16.0    // radius from which the aperture vignetting is rendered

    // Constants of the compositing rule (fitted offline against pupil-sampled truth, upstream RULE).
    private const val RULE_KEEP = 0.22f
    private const val RULE_LINK = 0.15f
    private const val RULE_GAP = 2.0f
    private const val RULE_CLOSE = 0.06f

    /**
     * Signed, sorted layer centres (far side positive), each radius scaled by
     * `min(1, workLong / 3072)` — including the 0 and the [LAYER_MAX] endpoints. Internal so the
     * unit tests can assert the proportional scaling with [BokehOptions.workLong].
     */
    internal fun signedCentres(workLong: Int): List<Float> {
        val s = min(1f, workLong.toFloat() / 3072f)
        val pos = LAYER_CENTERS.drop(1).map { (it * s).toFloat() }
        val set = LinkedHashSet<Float>(pos.size * 2 + 1)
        for (c in pos) set.add(-c)
        set.add(0f)
        for (c in pos) set.add(c)
        return set.toList().sorted()
    }

    /**
     * Signed circle-of-confusion radius in px on a full-frame sensor whose long side is [longSidePx].
     * Behind focus is positive, in front is negative. [photoFocalMm] applies the perspective scaling
     * of `to_lens_scale`: every distance is multiplied by `lensFocalMm / photoFocalMm` before the
     * thin-lens formula.
     */
    fun cocRadiusPx(
        depthM: Float,
        focusM: Float,
        lensFocalMm: Float,
        fNumber: Float,
        longSidePx: Int,
        photoFocalMm: Float? = null,
    ): Float {
        require(lensFocalMm > 0f) { "lensFocalMm must be > 0" }
        require(fNumber > 0f) { "fNumber must be > 0" }
        require(longSidePx > 0) { "longSidePx must be > 0" }
        val k = if (photoFocalMm != null && photoFocalMm > 0f) lensFocalMm / photoFocalMm else 1f
        val zf = focusM * k * 1000f                                  // mm
        val z = max(depthM * k, 0.05f) * 1000f                       // mm, clamp_min(0.05) on the scaled depth
        val apertureR = 0.5f * lensFocalMm / fNumber
        val rMm = apertureR * lensFocalMm / max(zf - lensFocalMm, 1.0f) * (z - zf) / z
        return rMm * (longSidePx.toFloat() / SENSOR_LONG_MM.toFloat())
    }

    /**
     * Apply the bokeh stage to interleaved unsigned RGB16 linear camera light. Returns a new
     * interleaved RGB16 array. With no depth map the frame is at the focus plane everywhere, so every
     * CoC is 0 and a copy of the input is returned (no blur, no crash).
     */
    fun apply(rgb16: ShortArray, width: Int, height: Int, depth: DepthMap?, options: BokehOptions): ShortArray {
        require(width > 0 && height > 0) { "image dimensions must be positive: $width x $height" }
        require(rgb16.size == width * height * 3) {
            "rgb16 length ${rgb16.size} != width*height*3 ${width * height * 3}"
        }
        require(options.focalMm > 0f) { "focalMm must be > 0" }
        require(options.fNumber in FNUM_RANGE.first..FNUM_RANGE.second) {
            "fNumber ${options.fNumber} outside ${FNUM_RANGE.first} .. ${FNUM_RANGE.second}"
        }
        require(options.workLong >= 16) { "workLong must be >= 16" }
        if (options.photoFocalMm != null) require(options.photoFocalMm > 0f) { "photoFocalMm must be > 0" }
        if (depth == null) return rgb16.copyOf()

        val look = LOOK_PARAMS.getValue(options.look)
        val longSide = max(width, height)
        val scale = min(1f, options.workLong.toFloat() / longSide.toFloat())
        val wW = max(16, Math.round(width * scale))
        val hW = max(16, Math.round(height * scale))

        // full-resolution scene-linear light, planar, normalized so 1.0 = the 16-bit clip level
        val full = toPlanar(rgb16, width, height)
        // area-integrated downsample to the working resolution
        val img = downsampleArea(full, width, height, wW, hW)

        // metric depth at the working resolution
        val depthW = depth.resample(wW, hW)
        val d = depthW.values
        val longPx = max(wW, hW)

        val focus = options.focusM ?: autoFocus(d, wW, hW)

        // signed CoC, with the depth-of-field tolerance and a 5x5 median (upstream: coc -> _median5 -> clamp)
        val coc = FloatArray(wW * hW) { i ->
            cocRadiusPx(d[i], focus, options.focalMm, options.fNumber, longPx, options.photoFocalMm)
        }
        val dof = (DOF_BASE * options.workLong / 3072.0).toFloat()
        for (i in coc.indices) {
            val a = abs(coc[i])
            coc[i] = if (a <= dof) 0f else if (coc[i] >= 0f) a - dof else -(a - dof)
        }
        val cT = median5(coc, wW, hW)
        val maxRadius = (LAYER_MAX * options.workLong / 3072.0).toFloat()
        var anyBlur = false
        for (i in cT.indices) {
            val v = cT[i].coerceIn(-maxRadius, maxRadius)
            cT[i] = v
            if (v != 0f) anyBlur = true
        }
        // a true focus plane: every CoC is 0 -> nothing to blur, hand back the input untouched
        if (!anyBlur) return rgb16.copyOf()

        // spherical-aberration looks build their spots from a thin lens; the rest use the pupil itself
        val sa3 = look.sa3 * (1.4f / options.fNumber).pow(3) * (options.focalMm / 50f)
        val sa5 = look.sa5 * (1.4f / options.fNumber).pow(5) * (options.focalMm / 50f)
        val catEff = min(1.1f, look.cat * (1.4f / options.fNumber))
        val hasSA = sa3 != 0f || sa5 != 0f
        val optic = if (hasSA) ThinLensOptic(sa3, sa5, catEff) else null
        val lookEff = look.copy(cat = catEff)

        renderImpl(img, cT, signedCentres(options.workLong), lookEff, optic, wW, hW)
        val acc = renderBuffer
        val vis = renderVis

        // full-resolution detail where the pixel is in focus (upstream: out += (full - base) * g)
        val out = if (scale < 1f) {
            val accFull = bilinearResize(acc, wW, hW, width, height)
            val baseFull = bilinearResize(img, wW, hW, width, height)
            val g = bilinearResize(vis, wW, hW, width, height)
            val n = width * height
            val result = Array(3) { FloatArray(n) }
            for (c in 0 until 3) {
                val ac = accFull[c]; val bc = baseFull[c]; val fc = full[c]; val r = result[c]
                for (i in 0 until n) {
                    val gg = g[c][i].coerceIn(0f, 1f)
                    r[i] = ac[i] + (fc[i] - bc[i]) * gg
                }
            }
            result
        } else {
            acc
        }
        return toInterleaved(out, width * height)
    }

    // ---- render buffers (written by [renderImpl], read by [apply]; single-threaded use) ----
    private lateinit var renderBuffer: Array<FloatArray>
    private lateinit var renderVis: Array<FloatArray>

    private fun renderImpl(
        img: Array<FloatArray>,
        cT: FloatArray,
        signed: List<Float>,
        look: LookParams,
        optic: ThinLensOptic?,
        wW: Int,
        hW: Int,
    ) {
        val channels = 3
        val total = wW * hW
        val n = signed.size

        // active layers: those that own a pixel (or are adjacent to one that does)
        val sc = signed.toFloatArray()
        val hit = IntArray(n)
        for (v in cT) {
            val i = bucketize(v, sc).coerceIn(1, n - 1)
            hit[i]++
        }
        val active = ArrayList<Int>(n)
        for (j in 0 until n) if (hit[j] > 0 || (j + 1 < n && hit[j + 1] > 0)) active.add(j)
        if (active.isEmpty()) {
            // everything is exactly in focus: pass the working image through
            renderBuffer = img.copyOf()
            renderVis = Array(channels) { FloatArray(total) { 1f } }
            return
        }

        val acc = Array(channels) { FloatArray(total) { 1e-3f } }
        var front = FloatArray(total) { 1f }
        var taken = FloatArray(total)
        val tot = FloatArray(total) { 1e-3f }
        val vis = Array(channels) { FloatArray(total) }

        val nextList = active.drop(1) + listOf(n)
        for (idx in active.indices) {
            val j = active[idx]
            val nxt = nextList[idx]
            val c = sc[j]
            val r = abs(c)
            val lo = if (j > 0) sc[j - 1] else c - 1e9f
            val hi = if (j < n - 1) sc[j + 1] else c + 1e9f
            val wJ = layerWeight(cT, lo, c, hi)
            // no hidden "behind" surface in the CPU port: hJ = 0, v = trust * wJ with trust = 1
            val v = wJ
            // pa = [img * v, v, v]  (color premultiplied by coverage, alpha, weight)
            val pa = Array(5) { ci ->
                when (ci) {
                    in 0 until 3 -> mul(img[ci], v)
                    else -> v.copyOf()
                }
            }
            val side = if (c > 0f) 1 else -1
            val b: Array<FloatArray>
            if (r < 0.3f && optic == null) {
                // sharp outlines: antialiased, not stair-stepped (upstream: _gauss(pa, 0.7))
                b = gaussBlur(pa, wW, hW, 0.7f)
            } else {
                b = blurLayer(pa, wW, hW, r, look, side, optic)
            }
            val b0 = b[0]; val b1 = b[1]; val b2 = b[2]; val bW = b[3]; val bA = b[4]
            // a = alpha (v after blur), col = color * (alpha / weight)
            val a = FloatArray(total) { i -> max(bA[i], 0f) }
            val col0 = FloatArray(total) { i -> max(b0[i], 0f) * min(max(bA[i], 0f) / max(bW[i], 1e-3f), 20f) }
            val col1 = FloatArray(total) { i -> max(b1[i], 0f) * min(max(bA[i], 0f) / max(bW[i], 1e-3f), 20f) }
            val col2 = FloatArray(total) { i -> max(b2[i], 0f) * min(max(bA[i], 0f) / max(bW[i], 1e-3f), 20f) }

            // near-to-far composite (upstream render loop)
            val t = FloatArray(total)
            for (i in 0 until total) {
                val ai = a[i]
                t[i] = front[i] * min(ai, max(1f - taken[i], 0f)) / max(ai, 1e-6f)
            }
            for (i in 0 until total) taken[i] = taken[i] + a[i]
            val gap = nxt - j
            val empty = FloatArray(total)
            if (gap > 1) {
                val e = 1.0 - RULE_KEEP.pow(gap.toFloat())
                for (i in 0 until total) empty[i] = e.toFloat()
            } else {
                for (i in 0 until total) {
                    empty[i] = (1f - RULE_KEEP) * (1f - min(a[i] / RULE_LINK, 1f))
                }
            }
            val passed = FloatArray(total)
            for (i in 0 until total) {
                val tk = taken[i]
                passed[i] = front[i] * max(1f - tk - RULE_CLOSE * tk.pow(12f), 0f)
            }
            val newTaken = FloatArray(total)
            val newFront = FloatArray(total)
            for (i in 0 until total) {
                val tk = taken[i].coerceIn(0f, 1f) * (1f - empty[i])
                newTaken[i] = tk
                newFront[i] = if (tk < 1f) passed[i] / max(1f - tk, 1e-3f) else front[i]
            }
            front = newFront; taken = newTaken
            for (i in 0 until total) {
                acc[0][i] += t[i] * col0[i]
                acc[1][i] += t[i] * col1[i]
                acc[2][i] += t[i] * col2[i]
                tot[i] += t[i] * a[i]
            }
            if (r < 1.5f) {
                val share = FloatArray(total) { i -> wJ[i] * max(1f - abs(cT[i]) / 1.5f, 0f) }
                val smoothed = gaussBlur(arrayOf(share), wW, hW, 0.7f)[0]
                for (ci in 0 until 3) for (i in 0 until total) vis[ci][i] += t[i] * smoothed[i]
            }
        }
        for (c in 0 until 3) for (i in 0 until total) acc[c][i] /= max(tot[i], 1e-6f)
        renderBuffer = acc
        renderVis = vis
    }

    // ------------------------------------------------------------------ optics: thin-lens SA spots

    private class ThinLensOptic(val a3: Float, val a5: Float, val cat: Float) {
        val shift: Float = run {
            // focused where the core holds the most light (upstream ThinLens.__init__)
            val m = 400
            val rho = DoubleArray(m) { it / (m - 1).toDouble() }
            val shTop = 1.2 * (a3 + a5).toDouble()
            var best = Double.NEGATIVE_INFINITY
            var bestSh = 0.0
            var si = 0
            while (si < m) {
                val sh = si * shTop / (m - 1).toDouble()
                var s = 0.0
                for (ri in 0 until m) {
                    val rhoi = rho[ri]
                    val x = sh * rhoi - a3 * rhoi.pow(3) - a5 * rhoi.pow(5)
                    s += exp(-x * x / (2 * 0.012 * 0.012)) * rhoi
                }
                if (s > best) { best = s; bestSh = sh }
                si++
            }
            bestSh.toFloat()
        }

        /** Build the PSF kernel (square, sum 1) for a layer of radius [r] px at the given frame position. */
        fun spot(r: Float, side: Int, nodeX: Double, nodeY: Double, w: Int, h: Int): FloatArray {
            val pxPerMm = max(w, h) / 36.0
            val cocMm = side * r * 36.0 / max(w, h)
            val heightMm = hypot(nodeX, nodeY) / pxPerMm
            // pupil grid: enough rays to resolve the spot (upstream _splat scales n with spot size)
            val rMaxPx = r.toDouble()
            val n = max(65, min(480, (7 * min(rMaxPx, 60.0)).roundToInt()))
            val g = DoubleArray(n) { -1.05 + 2.1 * it / (n - 1) }
            val e = (cat * min(1.0, heightMm / 21.6).pow(1.3) * 0.72).toFloat()
            // estimate kernel radius from the largest landing distance
            var eMax = 0.0
            // pass 1: find extent
            for (iy in 0 until n) {
                val ww = g[iy]
                for (ix in 0 until n) {
                    val uu = g[ix]
                    val rho = sqrt(uu * uu + ww * ww)
                    val mrg = min(1.0 - rho, min(1.0 - hypot(uu - e, ww), 1.0 - hypot(uu + e, ww)))
                    if (mrg <= 0) continue
                    val sc = (cocMm + shift - a3 * rho * rho - a5 * rho * rho * rho * rho) * pxPerMm
                    val lx = uu * sc; val ly = ww * sc
                    val dd = max(abs(lx), abs(ly))
                    if (dd > eMax) eMax = dd
                }
            }
            if (eMax < 1.0) eMax = 1.0
            val R = min(ceil(eMax).toInt() + 2, 80)
            val k = 2 * R + 1
            val accum = FloatArray(k * k)
            var total = 0f
            for (iy in 0 until n) {
                val ww = g[iy]
                for (ix in 0 until n) {
                    val uu = g[ix]
                    val rho = sqrt(uu * uu + ww * ww)
                    val mrg = min(1.0 - rho, min(1.0 - hypot(uu - e, ww), 1.0 - hypot(uu + e, ww)))
                    if (mrg <= 0) continue
                    val sc = (cocMm + shift - a3 * rho * rho - a5 * rho * rho * rho * rho) * pxPerMm
                    val lx = uu * sc + R
                    val ly = ww * sc + R
                    val x0 = floor(lx).toInt(); val y0 = floor(ly).toInt()
                    if (x0 < 0 || y0 < 0 || x0 >= k - 1 || y0 >= k - 1) continue
                    val fx = (lx - x0).toFloat(); val fy = (ly - y0).toFloat()
                    val w00 = (1 - fx) * (1 - fy)
                    val w10 = fx * (1 - fy)
                    val w01 = (1 - fx) * fy
                    val w11 = fx * fy
                    accum[y0 * k + x0] += w00
                    accum[y0 * k + x0 + 1] += w10
                    accum[(y0 + 1) * k + x0] += w01
                    accum[(y0 + 1) * k + x0 + 1] += w11
                    total += 1f
                }
            }
            if (total <= 0f) {
                // fallback: a unit delta at the centre
                accum[R * k + R] = 1f
                return accum
            }
            if (R > 16) smooth(accum, k)
            var s = 0f; for (v in accum) s += v
            if (s > 0f) for (i in accum.indices) accum[i] /= s
            return accum
        }

        private fun smooth(kernel: FloatArray, k: Int) {
            // light 5x5 gaussian to break up the ray-grid pattern (upstream _splat tail)
            val w = floatArrayOf(1f, 4f, 6f, 4f, 1f)
            val ws = 16f
            val tmp = FloatArray(kernel.size)
            for (y in 0 until k) for (x in 0 until k) {
                var s = 0f
                for (dy in -2..2) {
                    val yy = (y + dy).coerceIn(0, k - 1)
                    val wy = w[dy + 2]
                    var row = 0f
                    for (dx in -2..2) {
                        val xx = (x + dx).coerceIn(0, k - 1)
                        row += kernel[yy * k + xx] * w[dx + 2]
                    }
                    s += row * wy
                }
                tmp[y * k + x] = s / (ws * ws)
            }
            tmp.copyInto(kernel)
        }
    }

    // ------------------------------------------------------------------ aperture kernel (pupil)

    /** Aperture kernel of radius [r] px: the pupil's transmission (disc / blades / apod / onion / vignetting). */
    private fun makeKernel(r: Float, look: LookParams, side: Int, e: Float, theta: Float, ringR: Float? = null): FloatArray {
        val R = ceil(r.toDouble()).toInt() + 1
        val k = 2 * R + 1
        val out = FloatArray(k * k)
        val rf = r.toDouble()
        val cover = DoubleArray(k * k)
        var maxCover = 0.0
        for (iy in 0 until k) {
            val py = iy - R
            for (ix in 0 until k) {
                val px = ix - R
                val dist = sqrt((px * px + py * py).toDouble())
                val dd = if (look.blades >= 3) {
                    val pd = polyDist(px / rf, py / rf, look.blades) * rf
                    look.roundness * dist + (1 - look.roundness) * pd
                } else dist
                var cv = (rf - dd + 0.5).coerceIn(0.0, 1.0)
                if (e > 1e-3) {
                    val ox = e * r * cos(theta.toDouble())
                    val oy = e * r * sin(theta.toDouble())
                    val d1 = sqrt((px - ox) * (px - ox) + (py - oy) * (py - oy))
                    val d2 = sqrt((px + ox) * (px + ox) + (py + oy) * (py + oy))
                    val clip = ((rf - d1 + 0.5).coerceIn(0.0, 1.0)) * ((rf - d2 + 0.5).coerceIn(0.0, 1.0))
                    cv *= clip
                }
                cover[iy * k + ix] = cv
                if (cv > maxCover) maxCover = cv
            }
        }
        if (maxCover <= 0.0) {
            out[R * k + R] = 1f
            return out
        }
        for (iy in 0 until k) {
            for (ix in 0 until k) {
                val px = ix - R; val py = iy - R
                val dist = sqrt((px * px + py * py).toDouble())
                val dd = if (look.blades >= 3) {
                    val pd = polyDist(px / rf, py / rf, look.blades) * rf
                    look.roundness * dist + (1 - look.roundness) * pd
                } else dist
                val rho = (dd / rf).coerceIn(0.0, 1.0)
                var wgt = exp(-look.apod * rho * rho)
                if (look.ring > 0f) {
                    val rr = ringR ?: r
                    val amp = look.ring * side * min(1.6, 60.0 / rr)
                    wgt *= 1.0 + amp * cos(2 * Math.PI * look.ringN * rho)
                }
                val cv = cover[iy * k + ix]
                val v = cv * max(wgt, 0.02)
                out[iy * k + ix] = v.toFloat()
            }
        }
        var s = 0f; for (v in out) s += v
        if (s > 0f) for (i in out.indices) out[i] /= s
        return out
    }

    private fun polyDist(px: Double, py: Double, blades: Int): Double {
        val rot = 0.3
        var maxProj = Double.NEGATIVE_INFINITY
        for (i in 0 until blades) {
            val ang = i * (2 * Math.PI / blades) + rot
            val proj = px * cos(ang) + py * sin(ang)
            if (proj > maxProj) maxProj = proj
        }
        return maxProj / cos(Math.PI / blades)
    }

    // ------------------------------------------------------------------ layer blur (reduced resolution + conv)

    private fun reduction(r: Float, look: LookParams): Int {
        if (r <= DIRECT_MAX) return 1
        val target = if (r >= CELLS_MIN) look.fine.toDouble() else 4.0
        val rd = r.toDouble()
        return max(1, 2.0.pow(floor(ln(rd / target) / ln(2.0)).toInt()).toInt())
    }

    private fun blurLayer(
        pa: Array<FloatArray>,
        w: Int,
        h: Int,
        r: Float,
        look: LookParams,
        side: Int,
        optic: ThinLensOptic?,
    ): Array<FloatArray> {
        val f = reduction(r, look)
        if (f == 1 && r <= DIRECT_MAX && optic == null) {
            val ker = makeKernel(r, look, side, 0f, 0f)
            return conv(pa, w, h, ker)
        }
        val rw = max(1, w / f)
        val rh = max(1, h / f)
        val x = downsampleArea(pa, w, h, rw, rh)
        val rr = r / f
        val b = if (look.cat > 0f && rr >= CELLS_MIN) {
            convCells(x, rw, rh, rr, look, side, optic)
        } else {
            val ker = if (optic != null) optic.spot(rr, side, 0.0, 0.0, rw, rh)
                      else makeKernel(rr, look, side, 0f, 0f, r)
            conv(x, rw, rh, ker)
        }
        return bilinearResize(b, rw, rh, w, h)
    }

    /** Position-dependent vignetting: a grid of kernels, bilinearly blended per pixel. */
    private fun convCells(
        x: Array<FloatArray>,
        w: Int,
        h: Int,
        r: Float,
        look: LookParams,
        side: Int,
        optic: ThinLensOptic?,
    ): Array<FloatArray> {
        val G = if (look.cat > 0.6) 5 else 4
        val ch = ceil(h.toDouble() / G).toInt()
        val cw = ceil(w.toDouble() / G).toInt()
        val diag = hypot(w.toDouble(), h.toDouble()) / 2.0
        // (G+1) x (G+1) corner kernels
        val nodes = Array((G + 1) * (G + 1)) { FloatArray(0) }
        for (i in 0..G) for (j in 0..G) {
            val dx = j * cw - w / 2.0
            val dy = i * ch - h / 2.0
            val e = (look.cat * min(1.0, hypot(dx, dy) / diag).pow(1.3) * 0.72).toFloat()
            val theta = atan2(dy, dx).toFloat()
            nodes[i * (G + 1) + j] = if (optic != null) optic.spot(r, side, dx, dy, w, h)
            else makeKernel(r, look, side, e, theta, r)
        }
        // convolve the whole reduced image with every corner kernel
        val blurs = Array(nodes.size) { conv(x, w, h, nodes[it]) }
        val out = Array(x.size) { FloatArray(w * h) }
        for (y in 0 until h) {
            val gy = (y + 0.5) / ch
            val iy0 = min(gy.toInt().coerceIn(0, G), G - 1)
            val ty = (gy - iy0).coerceIn(0.0, 1.0)
            for (xPx in 0 until w) {
                val gx = (xPx + 0.5) / cw
                val ix0 = min(gx.toInt().coerceIn(0, G), G - 1)
                val tx = (gx - ix0).coerceIn(0.0, 1.0)
                val idx = y * w + xPx
                val w00 = ((1 - ty) * (1 - tx)).toFloat()
                val w10 = (ty * (1 - tx)).toFloat()
                val w01 = ((1 - ty) * tx).toFloat()
                val w11 = (ty * tx).toFloat()
                val b00 = blurs[iy0 * (G + 1) + ix0]
                val b10 = blurs[(iy0 + 1) * (G + 1) + ix0]
                val b01 = blurs[iy0 * (G + 1) + ix0 + 1]
                val b11 = blurs[(iy0 + 1) * (G + 1) + ix0 + 1]
                for (c in out.indices) {
                    out[c][idx] = b00[c][idx] * w00 + b10[c][idx] * w10 + b01[c][idx] * w01 + b11[c][idx] * w11
                }
            }
        }
        return out
    }

    // ------------------------------------------------------------------ convolution

    private fun conv(channels: Array<FloatArray>, w: Int, h: Int, kernel: FloatArray): Array<FloatArray> {
        val k = sqrt(kernel.size.toDouble()).roundToInt()
        val R = (k - 1) / 2
        return if (k <= 17) convDirect(channels, w, h, kernel, R)
        else convFft(channels, w, h, kernel, k, R)
    }

    private fun convDirect(channels: Array<FloatArray>, w: Int, h: Int, kernel: FloatArray, R: Int): Array<FloatArray> {
        val out = Array(channels.size) { FloatArray(w * h) }
        for (c in channels.indices) {
            val src = channels[c]; val dst = out[c]
            for (y in 0 until h) {
                for (x in 0 until w) {
                    var s = 0f
                    var ki = 0
                    for (dy in -R..R) {
                        val sy = reflect(y + dy, h)
                        for (dx in -R..R) {
                            val sx = reflect(x + dx, w)
                            s += src[sy * w + sx] * kernel[ki++]
                        }
                    }
                    dst[y * w + x] = s
                }
            }
        }
        return out
    }

    private fun reflect(i: Int, n: Int): Int {
        if (i < 0) return -i
        if (i >= n) return 2 * (n - 1) - i
        return i
    }

    private fun convFft(channels: Array<FloatArray>, w: Int, h: Int, kernel: FloatArray, k: Int, R: Int): Array<FloatArray> {
        val P = nextPow2(h + 2 * R)
        val Q = nextPow2(w + 2 * R)
        // reflect-pad the image by R, then zero-pad to P x Q
        val pw = w + 2 * R
        val ph = h + 2 * R
        val reImg = DoubleArray(P * Q)
        val imImg = DoubleArray(P * Q)
        val out = Array(channels.size) { FloatArray(w * h) }
        val reKer = DoubleArray(P * Q)
        val imKer = DoubleArray(P * Q)
        for (y in 0 until k) for (x in 0 until k) reKer[y * Q + x] = kernel[y * k + x].toDouble()
        fft2(reKer, imKer, P, Q, false)
        for (c in channels.indices) {
            val src = channels[c]
            for (y in 0 until ph) {
                val sy = reflect(y - R, h)
                for (x in 0 until pw) {
                    val sx = reflect(x - R, w)
                    reImg[y * Q + x] = src[sy * w + sx].toDouble()
                }
                for (x in pw until Q) reImg[y * Q + x] = 0.0
            }
            for (y in ph until P) for (x in 0 until Q) reImg[y * Q + x] = 0.0
            for (i in imImg.indices) imImg[i] = 0.0
            fft2(reImg, imImg, P, Q, false)
            val reOut = DoubleArray(P * Q)
            val imOut = DoubleArray(P * Q)
            for (i in 0 until P * Q) {
                val a = reImg[i]; val b = imImg[i]; val cc = reKer[i]; val d = imKer[i]
                reOut[i] = a * cc - b * d
                imOut[i] = a * d + b * cc
            }
            fft2(reOut, imOut, P, Q, true)
            val dst = out[c]
            for (y in 0 until h) {
                val srcy = 2 * R + y
                for (x in 0 until w) dst[y * w + x] = reOut[srcy * Q + 2 * R + x].toFloat()
            }
        }
        return out
    }

    private fun nextPow2(n: Int): Int {
        var p = 1
        while (p < n) p = p shl 1
        return p
    }

    // in-place 2-D FFT (P rows x Q cols), both powers of two
    private fun fft2(re: DoubleArray, im: DoubleArray, P: Int, Q: Int, inverse: Boolean) {
        val row = DoubleArray(Q)
        val rowIm = DoubleArray(Q)
        for (y in 0 until P) {
            val off = y * Q
            for (x in 0 until Q) { row[x] = re[off + x]; rowIm[x] = im[off + x] }
            fft1(row, rowIm, inverse)
            for (x in 0 until Q) { re[off + x] = row[x]; im[off + x] = rowIm[x] }
        }
        val col = DoubleArray(P)
        val colIm = DoubleArray(P)
        for (x in 0 until Q) {
            for (y in 0 until P) { col[y] = re[y * Q + x]; colIm[y] = im[y * Q + x] }
            fft1(col, colIm, inverse)
            for (y in 0 until P) { re[y * Q + x] = col[y]; im[y * Q + x] = colIm[y] }
        }
    }

    private fun fft1(re: DoubleArray, im: DoubleArray, inverse: Boolean) {
        val n = re.size
        // bit reversal
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = 2.0 * Math.PI / len * if (inverse) -1.0 else 1.0
            val wlenR = cos(ang); val wlenI = sin(ang)
            var i = 0
            while (i < n) {
                var wR = 1.0; var wI = 0.0
                val half = len / 2
                for (k in 0 until half) {
                    val uR = re[i + k]; val uI = im[i + k]
                    val idx = i + k + half
                    val vR = re[idx] * wR - im[idx] * wI
                    val vI = re[idx] * wI + im[idx] * wR
                    re[i + k] = uR + vR; im[i + k] = uI + vI
                    re[idx] = uR - vR; im[idx] = uI - vI
                    val nwR = wR * wlenR - wI * wlenI
                    wI = wR * wlenI + wI * wlenR
                    wR = nwR
                }
                i += len
            }
            len = len shl 1
        }
        if (inverse) {
            val inv = 1.0 / n
            for (i in 0 until n) { re[i] *= inv; im[i] *= inv }
        }
    }

    // ------------------------------------------------------------------ image helpers

    private fun toPlanar(rgb16: ShortArray, width: Int, height: Int): Array<FloatArray> {
        val n = width * height
        val r = FloatArray(n); val g = FloatArray(n); val b = FloatArray(n)
        val inv = 1f / 65535f
        var p = 0
        for (i in 0 until n) {
            r[i] = (rgb16[p++].toInt() and 0xFFFF) * inv
            g[i] = (rgb16[p++].toInt() and 0xFFFF) * inv
            b[i] = (rgb16[p++].toInt() and 0xFFFF) * inv
        }
        return arrayOf(r, g, b)
    }

    private fun toInterleaved(planar: Array<FloatArray>, n: Int): ShortArray {
        val out = ShortArray(n * 3)
        val r = planar[0]; val g = planar[1]; val b = planar[2]
        var p = 0
        for (i in 0 until n) {
            out[p++] = (r[i].coerceIn(0f, 1f) * 65535f).roundToInt().toShort()
            out[p++] = (g[i].coerceIn(0f, 1f) * 65535f).roundToInt().toShort()
            out[p++] = (b[i].coerceIn(0f, 1f) * 65535f).roundToInt().toShort()
        }
        return out
    }

    /** Area-integrated (box-average) downsample, separable rows-then-columns. */
    private fun downsampleArea(src: Array<FloatArray>, sw: Int, sh: Int, dw: Int, dh: Int): Array<FloatArray> {
        if (dw == sw && dh == sh) return src.copyOf()
        val tmp = Array(src.size) { FloatArray(dw * sh) }
        for (c in src.indices) {
            val s = src[c]; val t = tmp[c]
            for (y in 0 until sh) {
                val row = downsample1D(s, y * sw, sw, dw)
                row.copyInto(t, y * dw)
            }
        }
        val out = Array(src.size) { FloatArray(dw * dh) }
        for (c in src.indices) {
            val s = tmp[c]; val o = out[c]
            for (x in 0 until dw) {
                val col = FloatArray(sh) { y -> s[y * dw + x] }
                val r = downsample1D(col, 0, sh, dh)
                for (y in 0 until dh) o[y * dw + x] = r[y]
            }
        }
        return out
    }

    private fun downsample1D(src: FloatArray, off: Int, n: Int, m: Int): FloatArray {
        val out = FloatArray(m)
        for (i in 0 until m) {
            val start = i * n.toDouble() / m
            val end = (i + 1) * n.toDouble() / m
            val i0 = floor(start).toInt()
            val i1 = ceil(end).toInt()
            var sum = 0.0
            var wsum = 0.0
            for (k in i0 until i1) {
                if (k < 0 || k >= n) continue
                val a = max(k.toDouble(), start)
                val b = min((k + 1).toDouble(), end)
                val w = b - a
                if (w <= 0) continue
                sum += src[off + k] * w
                wsum += w
            }
            out[i] = if (wsum > 0) (sum / wsum).toFloat() else src[off + min(i0.coerceIn(0, n - 1), n - 1)]
        }
        return out
    }

    private fun bilinearResize(src: Array<FloatArray>, sw: Int, sh: Int, dw: Int, dh: Int): Array<FloatArray> {
        if (dw == sw && dh == sh) return src.copyOf()
        val out = Array(src.size) { FloatArray(dw * dh) }
        val sx = if (dw > 1) (sw - 1).toDouble() / (dw - 1) else 0.0
        val sy = if (dh > 1) (sh - 1).toDouble() / (dh - 1) else 0.0
        for (c in src.indices) {
            val s = src[c]; val o = out[c]
            for (y in 0 until dh) {
                val fy = (y * sy).coerceIn(0.0, (sh - 1).toDouble())
                val y0 = fy.toInt().coerceIn(0, sh - 1)
                val y1 = min(y0 + 1, sh - 1)
                val wy = (fy - y0).toFloat()
                for (x in 0 until dw) {
                    val fx = (x * sx).coerceIn(0.0, (sw - 1).toDouble())
                    val x0 = fx.toInt().coerceIn(0, sw - 1)
                    val x1 = min(x0 + 1, sw - 1)
                    val wx = (fx - x0).toFloat()
                    val v00 = s[y0 * sw + x0]
                    val v01 = s[y0 * sw + x1]
                    val v10 = s[y1 * sw + x0]
                    val v11 = s[y1 * sw + x1]
                    val top = v00 * (1f - wx) + v01 * wx
                    val bot = v10 * (1f - wx) + v11 * wx
                    o[y * dw + x] = top * (1f - wy) + bot * wy
                }
            }
        }
        return out
    }

    private fun median5(src: FloatArray, w: Int, h: Int): FloatArray {
        val out = FloatArray(w * h)
        val buf = FloatArray(25)
        for (y in 0 until h) {
            for (x in 0 until w) {
                var p = 0
                for (dy in -2..2) {
                    val sy = (y + dy).coerceIn(0, h - 1)
                    for (dx in -2..2) {
                        val sx = (x + dx).coerceIn(0, w - 1)
                        buf[p++] = src[sy * w + sx]
                    }
                }
                buf.sort()
                out[y * w + x] = buf[12]
            }
        }
        return out
    }

    private fun gaussBlur(channels: Array<FloatArray>, w: Int, h: Int, sigma: Float): Array<FloatArray> {
        val radius = ((Math.round(sigma * 8 + 1).toInt() or 1) - 1) / 2
        if (radius <= 0) return channels.copyOf()
        val k = 2 * radius + 1
        val kernel = FloatArray(k)
        var sum = 0f
        for (i in 0 until k) {
            val x = (i - radius).toFloat()
            val v = exp(-x * x / (2 * sigma * sigma))
            kernel[i] = v; sum += v
        }
        for (i in 0 until k) kernel[i] /= sum
        // horizontal
        val tmp = Array(channels.size) { FloatArray(w * h) }
        for (c in channels.indices) {
            val s = channels[c]; val t = tmp[c]
            for (y in 0 until h) for (x in 0 until w) {
                var v = 0f
                for (dx in -radius..radius) v += s[y * w + reflect(x + dx, w)] * kernel[dx + radius]
                t[y * w + x] = v
            }
        }
        // vertical
        val out = Array(channels.size) { FloatArray(w * h) }
        for (c in channels.indices) {
            val t = tmp[c]; val o = out[c]
            for (y in 0 until h) for (x in 0 until w) {
                var v = 0f
                for (dy in -radius..radius) v += t[reflect(y + dy, h) * w + x] * kernel[dy + radius]
                o[y * w + x] = v
            }
        }
        return out
    }

    private fun layerWeight(cT: FloatArray, lo: Float, c: Float, hi: Float): FloatArray {
        val out = FloatArray(cT.size)
        for (i in cT.indices) {
            val v = cT[i]
            val a = (v - lo) / (c - lo)
            val b = (hi - v) / (hi - c)
            out[i] = min(a, b).coerceIn(0f, 1f)
        }
        return out
    }

    private fun mul(a: FloatArray, b: FloatArray): FloatArray = FloatArray(a.size) { a[it] * b[it] }

    // bucketize: index of first sc >= value (like torch.bucketize)
    private fun bucketize(v: Float, sc: FloatArray): Int {
        var lo = 0; var hi = sc.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (sc[mid] < v) lo = mid + 1 else hi = mid
        }
        return lo
    }

    // ------------------------------------------------------------------ autofocus

    private fun autoFocus(depth: FloatArray, w: Int, h: Int): Float {
        // centre-weighted median of metric depth: the subject is expected near the middle and near.
        // (A full port of upstream's sharpness histogram is GPU-tuned; this keeps the same bias and
        //  never fails on a valid depth map.)
        val cx = w / 2; val cy = h / 2
        val r = max(w, h) / 4
        val samples = ArrayList<Float>(r * r)
        for (y in 0 until h) for (x in 0 until w) {
            if ((x - cx) * (x - cx) + (y - cy) * (y - cy) <= r * r) samples.add(depth[y * w + x])
        }
        if (samples.isEmpty()) {
            var m = 0f; for (v in depth) m += v; return m / depth.size
        }
        samples.sort()
        // front 30% within the centre disk (one focuses on the front of a subject)
        return samples[(samples.size * 0.3).toInt().coerceIn(0, samples.size - 1)]
    }
}
