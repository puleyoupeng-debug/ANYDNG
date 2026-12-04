package com.anycam.studio.bokeh

import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/** Seven analytic aperture looks; these are not prescription-based simulations of named lenses. */
enum class BokehLook(val label: String) {
    CLEAN("圆润 · 均匀圆盘"),
    CREAMY("奶油 · 变迹柔化"),
    SOAP("肥皂泡 · 细亮边"),
    NISEN("二线性 · 宽亮环"),
    CATEYE("猫眼 · 口径蚀"),
    ONION("洋葱圈 · 非球面波纹"),
    BLADES("叶片 · 七叶光圈"),
}

data class BokehOptions(
    val look: BokehLook = BokehLook.CLEAN,
    val focalMm: Float = 50f,
    val fNumber: Float = 1.4f,
    val focusM: Float? = null,
    val photoFocalMm: Float? = null,
    val workLong: Int = 768,
)

/** Scene-linear camera RGB16 depth-of-field renderer. RGB channels are interleaved. */
object BokehEngine {
    private const val WHITE = 65535f
    private const val MAX_COC_AT_3072 = 242f
    private val RADII = floatArrayOf(0f, 0.65f, 1.4f, 2.8f, 5f, 8.5f, 14f, 23f,
        38f, 62f, 100f, 160f, MAX_COC_AT_3072)

    /**
     * Applies depth-dependent blur in linear light. A missing depth map is explicitly replaced by a plane at
     * the focus distance (or 1 m for automatic focus), which is a sharp, safe fallback rather than a global blur.
     */
    @JvmStatic
    fun apply(
        rgb16: ShortArray,
        width: Int,
        height: Int,
        depth: DepthMap?,
        options: BokehOptions,
    ): ShortArray {
        require(width > 0 && height > 0) { "Image dimensions must be positive" }
        val pixels = width.toLong() * height
        require(pixels <= Int.MAX_VALUE.toLong() / 3 && rgb16.size == (pixels * 3L).toInt()) {
            "RGB16 size must be width * height * 3"
        }
        validateLens(options.focalMm, options.fNumber, options.photoFocalMm)
        options.focusM?.let { require(it.isFinite() && it > 0f) { "Focus distance must be positive" } }
        require(options.workLong > 0) { "workLong must be positive" }

        val fullLong = max(width, height)
        val scale = min(1f, options.workLong.toFloat() / fullLong)
        val workW = max(1, (width * scale).roundToInt())
        val workH = max(1, (height * scale).roundToInt())
        val workLong = max(workW, workH)

        val resizedDepth = depth?.resample(workW, workH)
        val focus = options.focusM ?: resizedDepth?.let(::autoFocus) ?: 1f
        val workDepth = resizedDepth ?: DepthMap.plane(workW, workH, focus)
        val coc = FloatArray(workW * workH)
        val maxRadius = MAX_COC_AT_3072 * workLong / 3072f
        val dof = 1.4f * workLong / 3072f
        var largest = 0f
        for (i in coc.indices) {
            val signed = signedCoc(workDepth.values[i], focus, options.focalMm, options.fNumber,
                workLong, options.photoFocalMm)
            val magnitude = max(0f, kotlin.math.abs(signed) - dof)
            val adjusted = if (signed < 0f) -magnitude else magnitude
            coc[i] = adjusted.coerceIn(-maxRadius, maxRadius)
            largest = max(largest, kotlin.math.abs(coc[i]))
        }
        // This also handles the no-depth plane without allocating work-resolution colour buffers.
        if (largest == 0f) return rgb16.copyOf()

        val workImage = downsampleInput(rgb16, width, height, workW, workH)
        val rendered = renderLayers(workImage, workW, workH, coc, options)
        return upsampleOutput(rgb16, width, height, depth!!, workImage, rendered,
            workW, workH, focus, options)
    }

    /** Signed thin-lens CoC radius on a 36 mm full-frame long side; behind focus is positive. */
    @JvmStatic
    fun cocRadiusPx(
        depthM: Float,
        focusM: Float,
        lensFocalMm: Float,
        fNumber: Float,
        longSidePx: Int,
        photoFocalMm: Float? = null,
    ): Float {
        require(depthM.isFinite() && depthM > 0f) { "Depth must be finite and greater than zero" }
        require(focusM.isFinite() && focusM > 0f) { "Focus distance must be positive" }
        require(longSidePx > 0) { "longSidePx must be positive" }
        validateLens(lensFocalMm, fNumber, photoFocalMm)
        return signedCoc(depthM, focusM, lensFocalMm, fNumber, longSidePx, photoFocalMm)
    }

    private fun validateLens(focalMm: Float, fNumber: Float, photoFocalMm: Float?) {
        require(focalMm.isFinite() && focalMm > 0f) { "Focal length must be positive" }
        require(fNumber.isFinite() && fNumber in 0.7f..22f) { "f-number must be in 0.7..22" }
        photoFocalMm?.let {
            require(it.isFinite() && it > 0f) { "Photo focal length must be positive" }
        }
    }

    private fun signedCoc(
        depthM: Float,
        focusM: Float,
        lensFocalMm: Float,
        fNumber: Float,
        longSidePx: Int,
        photoFocalMm: Float?,
    ): Float {
        // Scaling all distances by virtualFocal/photoFocal preserves the photographed perspective.
        val distanceScale = if (photoFocalMm == null) 1.0
        else lensFocalMm.toDouble() / photoFocalMm
        val f = lensFocalMm.toDouble()
        val z = max(0.05, depthM.toDouble() * distanceScale) * 1000.0
        val zf = focusM.toDouble() * distanceScale * 1000.0
        val apertureRadius = 0.5 * f / fNumber
        val radiusMm = apertureRadius * f / max(zf - f, 1.0) * (z - zf) / z
        return (radiusMm * longSidePx / 36.0).toFloat()
    }

    /** Median metric distance in the central half of the frame. */
    private fun autoFocus(depth: DepthMap): Float {
        val x0 = depth.width / 4
        val x1 = max(x0 + 1, (depth.width * 3 + 3) / 4).coerceAtMost(depth.width)
        val y0 = depth.height / 4
        val y1 = max(y0 + 1, (depth.height * 3 + 3) / 4).coerceAtMost(depth.height)
        val centre = FloatArray((x1 - x0) * (y1 - y0))
        var at = 0
        for (y in y0 until y1) {
            for (x in x0 until x1) centre[at++] = depth.values[y * depth.width + x]
        }
        centre.sort()
        val m = centre.size / 2
        return if (centre.size and 1 == 1) centre[m]
        else ((centre[m - 1].toDouble() + centre[m]) * 0.5).toFloat()
    }

    private fun downsampleInput(
        source: ShortArray,
        width: Int,
        height: Int,
        outW: Int,
        outH: Int,
    ): FloatArray {
        val out = FloatArray(outW * outH * 3)
        if (width == outW && height == outH) {
            for (i in out.indices) out[i] = (source[i].toInt() and 0xFFFF) / WHITE
            return out
        }
        // Exact area integration in linear light; source footprints partition the image when reducing.
        for (y in 0 until outH) {
            val top = y.toDouble() * height / outH
            val bottom = (y + 1).toDouble() * height / outH
            val iy0 = floor(top).toInt()
            val iy1 = min(height - 1, ceil(bottom).toInt() - 1)
            for (x in 0 until outW) {
                val left = x.toDouble() * width / outW
                val right = (x + 1).toDouble() * width / outW
                val ix0 = floor(left).toInt()
                val ix1 = min(width - 1, ceil(right).toInt() - 1)
                var r = 0.0
                var g = 0.0
                var b = 0.0
                for (sy in iy0..iy1) {
                    val wy = min(bottom, sy + 1.0) - max(top, sy.toDouble())
                    for (sx in ix0..ix1) {
                        val wx = min(right, sx + 1.0) - max(left, sx.toDouble())
                        val weight = wx * wy
                        val at = (sy * width + sx) * 3
                        r += (source[at].toInt() and 0xFFFF) * weight
                        g += (source[at + 1].toInt() and 0xFFFF) * weight
                        b += (source[at + 2].toInt() and 0xFFFF) * weight
                    }
                }
                val norm = WHITE * (right - left) * (bottom - top)
                val at = (y * outW + x) * 3
                out[at] = (r / norm).toFloat()
                out[at + 1] = (g / norm).toFloat()
                out[at + 2] = (b / norm).toFloat()
            }
        }
        return out
    }

    /** Positive (background) and negative (foreground) layers share zero but keep separate aperture sides. */
    private fun renderLayers(
        image: FloatArray,
        width: Int,
        height: Int,
        coc: FloatArray,
        options: BokehOptions,
    ): FloatArray {
        val centres = signedCentres(coc, max(width, height))
        val active = activeLayers(coc, centres)
        val count = width * height
        val acc = FloatArray(count * 3)
        val coverage = FloatArray(count)
        val sheet = FloatArray(count * 4)

        // Far to near: a sharp near surface blocks the background, while a soft near surface can spread over it.
        for (layer in centres.indices.reversed()) {
            if (!active[layer]) continue
            var any = false
            for (i in 0 until count) {
                val weight = layerWeight(coc[i], centres, layer)
                if (weight > 0f) any = true
                val s = i * 3
                val d = i * 4
                sheet[d] = image[s] * weight
                sheet[d + 1] = image[s + 1] * weight
                sheet[d + 2] = image[s + 2] * weight
                sheet[d + 3] = weight
            }
            if (!any) continue
            val radius = kotlin.math.abs(centres[layer])
            val side = if (centres[layer] < 0f) -1 else 1
            val blurred = blurSheet(sheet, width, height, radius, side, options)
            composite(blurred, width, height, acc, coverage)
        }
        for (i in 0 until count) {
            val a = coverage[i]
            val d = i * 3
            if (a > 1e-6f) {
                acc[d] /= a
                acc[d + 1] /= a
                acc[d + 2] /= a
            } else {
                acc[d] = image[d]
                acc[d + 1] = image[d + 1]
                acc[d + 2] = image[d + 2]
            }
        }
        return acc
    }

    internal fun signedCentres(coc: FloatArray, workLong: Int): FloatArray {
        require(workLong > 0) { "workLong must be positive" }
        val layerScale = min(1f, workLong / 3072f)
        var limit = 0f
        for (value in coc) limit = max(limit, kotlin.math.abs(value))
        val positive = ArrayList<Float>()
        positive.add(0f)
        for (radius in RADII) {
            val scaled = radius * layerScale
            if (scaled > 0f && scaled < limit) positive.add(scaled)
        }
        if (limit > 0f) positive.add(limit)
        val out = FloatArray(positive.size * 2 - 1)
        var at = 0
        for (i in positive.indices.reversed()) {
            if (positive[i] > 0f) out[at++] = -positive[i]
        }
        for (radius in positive) out[at++] = radius
        return out
    }

    private fun activeLayers(coc: FloatArray, centres: FloatArray): BooleanArray {
        val active = BooleanArray(centres.size)
        for (value in coc) {
            when {
                value <= centres.first() -> active[0] = true
                value >= centres.last() -> active[active.lastIndex] = true
                else -> {
                    var lo = 0
                    var hi = centres.lastIndex
                    var exact = false
                    while (hi - lo > 1) {
                        val mid = (lo + hi) ushr 1
                        when {
                            value == centres[mid] -> {
                                active[mid] = true
                                exact = true
                                break
                            }
                            value < centres[mid] -> hi = mid
                            else -> lo = mid
                        }
                    }
                    if (!exact) {
                        active[lo] = true
                        active[hi] = true
                    }
                }
            }
        }
        return active
    }

    private fun layerWeight(value: Float, centres: FloatArray, layer: Int): Float {
        val centre = centres[layer]
        if (value == centre) return 1f
        val weight = if (value < centre) {
            if (layer == 0) 0f
            else (value - centres[layer - 1]) / (centre - centres[layer - 1])
        } else {
            if (layer == centres.lastIndex) 0f
            else (centres[layer + 1] - value) / (centres[layer + 1] - centre)
        }
        return weight.coerceIn(0f, 1f)
    }

    private class Blurred(
        val data: FloatArray,
        val width: Int,
        val height: Int,
        val factor: Int,
    )

    private fun blurSheet(
        sheet: FloatArray,
        width: Int,
        height: Int,
        radius: Float,
        side: Int,
        options: BokehOptions,
    ): Blurred {
        if (radius == 0f) return Blurred(sheet, width, height, 1)
        val factor = reduction(radius, options.look)
        val reduced = if (factor == 1) Blurred(sheet, width, height, 1)
        else boxReduce(sheet, width, height, factor)
        val kernels = makeKernelSet(radius / factor, radius, side, options,
            reduced.width, reduced.height)
        return Blurred(convolve(reduced.data, reduced.width, reduced.height, kernels),
            reduced.width, reduced.height, factor)
    }

    private fun reduction(radius: Float, look: BokehLook): Int {
        if (radius <= 2f) return 1
        val target = if (look == BokehLook.ONION || look == BokehLook.BLADES) 10f else 5f
        val exponent = floor(ln(radius / target) / ln(2f) + 0.5f).toInt().coerceAtLeast(0)
        return 1 shl exponent
    }

    private fun boxReduce(source: FloatArray, width: Int, height: Int, factor: Int): Blurred {
        val outW = (width + factor - 1) / factor
        val outH = (height + factor - 1) / factor
        val out = FloatArray(outW * outH * 4)
        for (y in 0 until outH) {
            val y0 = y * factor
            val y1 = min(height, y0 + factor)
            for (x in 0 until outW) {
                val x0 = x * factor
                val x1 = min(width, x0 + factor)
                val norm = 1f / ((y1 - y0) * (x1 - x0))
                val d = (y * outW + x) * 4
                for (sy in y0 until y1) {
                    for (sx in x0 until x1) {
                        val s = (sy * width + sx) * 4
                        for (c in 0 until 4) out[d + c] += source[s + c]
                    }
                }
                for (c in 0 until 4) out[d + c] *= norm
            }
        }
        return Blurred(out, outW, outH, factor)
    }

    private class KernelSet(val kernels: Array<FloatArray>, val radius: Int, val grid: Int = 0)

    private fun makeKernelSet(
        radius: Float,
        fullRadius: Float,
        side: Int,
        options: BokehOptions,
        width: Int,
        height: Int,
    ): KernelSet {
        val apertureScale = 1.4f / options.fNumber
        val baseCat = when (options.look) {
            BokehLook.CATEYE -> 0.9f
            BokehLook.BLADES -> 0.35f
            else -> 0.4f
        }
        val cat = min(1.1f, baseCat * apertureScale)
        if (fullRadius < 12f || cat <= 0f) {
            return KernelSet(arrayOf(makeKernel(radius, fullRadius, side, options, 0f, 0f)),
                ceil(radius).toInt())
        }
        val grid = 4
        val kernels = Array((grid + 1) * (grid + 1)) { FloatArray(0) }
        val diagonal = hypot(width.toFloat(), height.toFloat()) * 0.5f
        for (j in 0..grid) {
            val dy = j.toFloat() * height / grid - height * 0.5f
            for (i in 0..grid) {
                val dx = i.toFloat() * width / grid - width * 0.5f
                val e = cat * min(1f, hypot(dx, dy) / diagonal).pow(1.3f) * 0.72f
                kernels[j * (grid + 1) + i] = makeKernel(radius, fullRadius, side, options,
                    e, atan2(dy, dx))
            }
        }
        return KernelSet(kernels, ceil(radius).toInt(), grid)
    }

    /** Normalized, non-negative aperture transmission; normalization is the energy-conservation invariant. */
    private fun makeKernel(
        radius: Float,
        fullRadius: Float,
        side: Int,
        options: BokehOptions,
        vignette: Float,
        theta: Float,
    ): FloatArray {
        val r = ceil(radius).toInt()
        val size = 2 * r + 1
        val out = FloatArray(size * size)
        if (radius == 0f) {
            out[0] = 1f
            return out
        }
        val apertureScale = 1.4f / options.fNumber
        val apod = if (options.look == BokehLook.CREAMY) 2.09f else 0f
        val ox = vignette * radius * cos(theta)
        val oy = vignette * radius * sin(theta)
        var sum = 0.0
        for (y in -r..r) {
            for (x in -r..r) {
                val distance = hypot(x.toFloat(), y.toFloat())
                var dd = distance
                if (options.look == BokehLook.BLADES) {
                    var projection = -Float.MAX_VALUE
                    for (blade in 0 until 7) {
                        projection = max(projection, x * BLADE_X[blade] + y * BLADE_Y[blade])
                    }
                    val polygon = projection / cos(Math.PI.toFloat() / 7f)
                    dd = 0.15f * distance + 0.85f * polygon
                }
                var cover = (radius - dd + 0.5f).coerceIn(0f, 1f)
                if (vignette > 1e-3f) {
                    val c1 = (radius - hypot(x - ox, y - oy) + 0.5f).coerceIn(0f, 1f)
                    val c2 = (radius - hypot(x + ox, y + oy) + 0.5f).coerceIn(0f, 1f)
                    cover *= c1 * c2
                }
                if (cover == 0f) continue
                val rho = (dd / radius).coerceIn(0f, 1f)
                var transmission = exp(-apod * rho * rho)
                when (options.look) {
                    BokehLook.SOAP -> {
                        val ring = exp(-((rho - 0.93f) / 0.065f).pow(2))
                        val strength = if (side > 0) 7f * apertureScale.pow(5)
                        else 0.55f * apertureScale.pow(3)
                        transmission *= 1f + strength * ring
                    }
                    BokehLook.NISEN -> {
                        val ring = exp(-((rho - 0.72f) / 0.19f).pow(2))
                        val strength = if (side > 0) 2.8f * apertureScale.pow(3)
                        else 0.45f * apertureScale.pow(2)
                        transmission *= 0.55f + 0.45f * (1f - rho) + strength * ring
                    }
                    BokehLook.ONION -> {
                        val amplitude = 0.22f * side * min(1.6f, 60f / fullRadius)
                        transmission *= 1f + amplitude * cos(2f * Math.PI.toFloat() * 6f * rho)
                    }
                    else -> Unit
                }
                val value = cover * transmission.coerceAtLeast(0.02f)
                out[(y + r) * size + x + r] = value
                sum += value
            }
        }
        if (sum <= 0.0) {
            out.fill(0f)
            out[r * size + r] = 1f
        } else {
            val norm = (1.0 / sum).toFloat()
            for (i in out.indices) out[i] *= norm
        }
        return out
    }

    private val BLADE_X = FloatArray(7) { cos(it * 2f * Math.PI.toFloat() / 7f + 0.3f) }
    private val BLADE_Y = FloatArray(7) { sin(it * 2f * Math.PI.toFloat() / 7f + 0.3f) }

    /** Clamped borders and normalized kernels prevent dark image edges. */
    private fun convolve(source: FloatArray, width: Int, height: Int, set: KernelSet): FloatArray {
        val out = FloatArray(source.size)
        val r = set.radius
        val size = 2 * r + 1
        val grid = set.grid
        for (y in 0 until height) {
            val gy = if (grid == 0) 0f else (y + 0.5f) * grid / height
            val ny = if (grid == 0) 0 else floor(gy).toInt().coerceIn(0, grid - 1)
            val ty = if (grid == 0) 0f else gy - ny
            for (x in 0 until width) {
                val gx = if (grid == 0) 0f else (x + 0.5f) * grid / width
                val nx = if (grid == 0) 0 else floor(gx).toInt().coerceIn(0, grid - 1)
                val tx = if (grid == 0) 0f else gx - nx
                val d = (y * width + x) * 4
                for (ky in -r..r) {
                    val sy = (y + ky).coerceIn(0, height - 1)
                    for (kx in -r..r) {
                        val sx = (x + kx).coerceIn(0, width - 1)
                        val ki = (ky + r) * size + kx + r
                        val weight: Float
                        if (grid == 0) {
                            weight = set.kernels[0][ki]
                        } else {
                            val stride = grid + 1
                            val k00 = set.kernels[ny * stride + nx][ki]
                            val k10 = set.kernels[ny * stride + nx + 1][ki]
                            val k01 = set.kernels[(ny + 1) * stride + nx][ki]
                            val k11 = set.kernels[(ny + 1) * stride + nx + 1][ki]
                            weight = (k00 + (k10 - k00) * tx) * (1f - ty) +
                                (k01 + (k11 - k01) * tx) * ty
                        }
                        if (weight == 0f) continue
                        val s = (sy * width + sx) * 4
                        for (c in 0 until 4) out[d + c] += source[s + c] * weight
                    }
                }
            }
        }
        return out
    }

    private fun composite(
        blurred: Blurred,
        width: Int,
        height: Int,
        acc: FloatArray,
        coverage: FloatArray,
    ) {
        for (y in 0 until height) {
            val sy = ((y + 0.5f) / blurred.factor - 0.5f)
                .coerceIn(0f, (blurred.height - 1).toFloat())
            val y0 = floor(sy).toInt()
            val y1 = min(y0 + 1, blurred.height - 1)
            val ty = sy - y0
            for (x in 0 until width) {
                val sx = ((x + 0.5f) / blurred.factor - 0.5f)
                    .coerceIn(0f, (blurred.width - 1).toFloat())
                val x0 = floor(sx).toInt()
                val x1 = min(x0 + 1, blurred.width - 1)
                val tx = sx - x0
                val p = y * width + x
                val i00 = (y0 * blurred.width + x0) * 4
                val i10 = (y0 * blurred.width + x1) * 4
                val i01 = (y1 * blurred.width + x0) * 4
                val i11 = (y1 * blurred.width + x1) * 4
                val topAlpha = blurred.data[i00 + 3] + (blurred.data[i10 + 3] - blurred.data[i00 + 3]) * tx
                val bottomAlpha = blurred.data[i01 + 3] + (blurred.data[i11 + 3] - blurred.data[i01 + 3]) * tx
                val alpha = (topAlpha + (bottomAlpha - topAlpha) * ty).coerceIn(0f, 1f)
                val pass = 1f - alpha
                for (c in 0 until 3) {
                    val top = blurred.data[i00 + c] + (blurred.data[i10 + c] - blurred.data[i00 + c]) * tx
                    val bottom = blurred.data[i01 + c] + (blurred.data[i11 + c] - blurred.data[i01 + c]) * tx
                    val value = top + (bottom - top) * ty
                    acc[p * 3 + c] = value + acc[p * 3 + c] * pass
                }
                coverage[p] = alpha + coverage[p] * pass
            }
        }
    }

    private fun upsampleOutput(
        source: ShortArray,
        width: Int,
        height: Int,
        depth: DepthMap,
        base: FloatArray,
        rendered: FloatArray,
        workW: Int,
        workH: Int,
        focus: Float,
        options: BokehOptions,
    ): ShortArray {
        val out = ShortArray(source.size)
        val workLong = max(workW, workH)
        val dof = 1.4f * workLong / 3072f
        for (y in 0 until height) {
            val wy = ((y + 0.5) * workH / height - 0.5)
                .coerceIn(0.0, (workH - 1).toDouble()).toFloat()
            val wy0 = floor(wy).toInt()
            val wy1 = min(wy0 + 1, workH - 1)
            val wty = wy - wy0
            val dy = ((y + 0.5) * depth.height / height - 0.5)
                .coerceIn(0.0, (depth.height - 1).toDouble()).toFloat()
            val dy0 = floor(dy).toInt()
            val dy1 = min(dy0 + 1, depth.height - 1)
            val dty = dy - dy0
            for (x in 0 until width) {
                val wx = ((x + 0.5) * workW / width - 0.5)
                    .coerceIn(0.0, (workW - 1).toDouble()).toFloat()
                val wx0 = floor(wx).toInt()
                val wx1 = min(wx0 + 1, workW - 1)
                val wtx = wx - wx0
                val dx = ((x + 0.5) * depth.width / width - 0.5)
                    .coerceIn(0.0, (depth.width - 1).toDouble()).toFloat()
                val dx0 = floor(dx).toInt()
                val dx1 = min(dx0 + 1, depth.width - 1)
                val dtx = dx - dx0
                val d00 = depth.values[dy0 * depth.width + dx0]
                val d10 = depth.values[dy0 * depth.width + dx1]
                val d01 = depth.values[dy1 * depth.width + dx0]
                val d11 = depth.values[dy1 * depth.width + dx1]
                val z = (d00 + (d10 - d00) * dtx) * (1f - dty) +
                    (d01 + (d11 - d01) * dtx) * dty
                val signed = signedCoc(z, focus, options.focalMm, options.fNumber,
                    workLong, options.photoFocalMm)
                val sharp = (1f - max(0f, kotlin.math.abs(signed) - dof) / 0.75f).coerceIn(0f, 1f)
                val p = y * width + x
                val wi00 = wy0 * workW + wx0
                val wi10 = wy0 * workW + wx1
                val wi01 = wy1 * workW + wx0
                val wi11 = wy1 * workW + wx1
                for (c in 0 until 3) {
                    val blurred = bilinear3(rendered, wi00, wi10, wi01, wi11, c, wtx, wty)
                    val low = bilinear3(base, wi00, wi10, wi01, wi11, c, wtx, wty)
                    val original = (source[p * 3 + c].toInt() and 0xFFFF) / WHITE
                    // Only the in-focus share receives full-resolution detail; the blur itself remains linear.
                    val value = blurred + (original - low) * sharp
                    out[p * 3 + c] = (value.coerceIn(0f, 1f) * WHITE).roundToInt().toShort()
                }
            }
        }
        return out
    }

    private fun bilinear3(
        data: FloatArray,
        i00: Int,
        i10: Int,
        i01: Int,
        i11: Int,
        channel: Int,
        tx: Float,
        ty: Float,
    ): Float {
        val top = data[i00 * 3 + channel] + (data[i10 * 3 + channel] - data[i00 * 3 + channel]) * tx
        val bottom = data[i01 * 3 + channel] + (data[i11 * 3 + channel] - data[i01 * 3 + channel]) * tx
        return top + (bottom - top) * ty
    }
}

/** Top-level spelling for callers that prefer a function import. */
fun cocRadiusPx(
    depthM: Float,
    focusM: Float,
    lensFocalMm: Float,
    fNumber: Float,
    longSidePx: Int,
    photoFocalMm: Float? = null,
): Float = BokehEngine.cocRadiusPx(depthM, focusM, lensFocalMm, fNumber, longSidePx, photoFocalMm)
