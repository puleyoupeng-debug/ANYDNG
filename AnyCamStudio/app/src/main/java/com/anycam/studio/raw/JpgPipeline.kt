package com.anycam.studio.raw

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max

/**
 * Converts an 8-bit Android Bitmap (decoded via BitmapFactory) into a
 * linearized RGB16 ShortArray that can be fed directly to ColorEngine's
 * display-space pipeline.  This lets AnyCam Studio process JPG / PNG /
 * WebP alongside RAW — all adjustments (exposure, WB, tone curves,
 * film simulations, Studio ISP) apply uniformly.
 *
 * The conversion path:
 *   Bitmap (ARGB_8888) → un-premultiply → gamma 2.2 linear → scale to 16-bit
 *
 * The result has the same layout as LibRaw's RGB16 output, just without the
 * black-level subtraction or Bayer demosaic that are RAW-only concerns.
 */
object JpgPipeline {

    private const val GAMMA = 2.2

    /**
     * Decode a JPG/PNG/WebP file to linear RGB16, subsampling large images so
     * that max(width,height) <= [maxDim] (2048 by default — matches the RAW
     * preview path).  The subsampling happens inside BitmapFactory, not in the
     * Java layer, so it's effectively free on huge camera JPEGs.
     */
    fun decodeToLinearRgb16(file: File, maxDim: Int = 2048): Triple<ShortArray, Int, Int> {
        // 1. Read bounds first (cheap)
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, boundsOpts)
        val bw = boundsOpts.outWidth
        val bh = boundsOpts.outHeight

        // 2. Compute inSampleSize (must be power of 2)
        val sample = run {
            var s = 1
            while (max(bw, bh) / s > maxDim) s *= 2
            s
        }

        // 3. Decode with subsampling — Android does this at the native (YUV) stage,
        //    O(inSampleSize^2) pixels never hit the Java heap.
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inJustDecodeBounds = false
        }
        val bmp = BitmapFactory.decodeFile(file.absolutePath, opts)
            ?: throw IllegalStateException("Failed to decode non-RAW image: ${file.name}")

        // 4. Convert pixel-by-pixel to linear RGB16 (gather + gamma + upscale to 16-bit).
        val w = bmp.width
        val h = bmp.height
        val argb = IntArray(w * h)
        bmp.getPixels(argb, 0, w, 0, 0, w, h)
        bmp.recycle()

        val rgb16 = ShortArray(w * h * 3)
        var out = 0
        for (p in argb) {
            val a = (p ushr 24) and 0xFF
            val r = (p ushr 16) and 0xFF
            val g = (p ushr 8) and 0xFF
            val b = p and 0xFF
            val invA = if (a > 0) 255.0 / a else 1.0
            val rr = if (a < 255) (r * invA).coerceIn(0.0, 255.0) else r.toDouble()
            val gg = if (a < 255) (g * invA).coerceIn(0.0, 255.0) else g.toDouble()
            val bb = if (a < 255) (b * invA).coerceIn(0.0, 255.0) else b.toDouble()
            rgb16[out++] = (linearize(rr / 255.0) * 65535.0 + 0.5).toInt().toShort()
            rgb16[out++] = (linearize(gg / 255.0) * 65535.0 + 0.5).toInt().toShort()
            rgb16[out++] = (linearize(bb / 255.0) * 65535.0 + 0.5).toInt().toShort()
        }
        Log.i("JpgPipeline", "decoded ${bw}×${bh} → ${w}×${h} (sample=$sample, maxDim=$maxDim)")
        return Triple(rgb16, w, h)
    }

    private fun linearize(c: Double): Double {
        val v = c.coerceIn(0.0, 1.0)
        return Math.pow(v, GAMMA)
    }
}
