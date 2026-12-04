package com.anycam.mobile.color

import kotlin.math.pow

/**
 * Builders for 256-entry per-channel tone curves (input/output both 0..255).
 * These capture the non-linear "character" of a camera's imaging pipeline
 * (toe / shoulder / lifted shadows) that a linear color matrix cannot express.
 */
object Curves {

    fun identity(): IntArray = IntArray(256) { it }

    fun builder(): Builder = Builder()

    class Builder {
        private val x = FloatArray(256) { it / 255f }

        /** Contrast around a pivot point (default mid-gray 0.5). s>1 = more contrast. */
        fun contrast(s: Float, pivot: Float = 0.5f) = apply {
            for (i in 0..255) x[i] = ((x[i] - pivot) * s + pivot).coerceIn(0f, 1f)
        }

        /** Lift the black point / shadows (Classic Chrome / Eterna look). */
        fun liftShadows(a: Float) = apply {
            for (i in 0..255) {
                val t = x[i]
                val shadow = (1f - t).coerceIn(0f, 1f)
                x[i] = (t + a * shadow * shadow * 0.6f).coerceIn(0f, 1f)
            }
        }

        /** Crush / deepen the shadows (Leica M9's deep 2048-step curve). */
        fun crushBlacks(a: Float) = apply {
            for (i in 0..255) {
                val t = x[i]
                val dark = (1f - t).coerceIn(0f, 1f)
                x[i] = (t - a * dark * dark * 0.5f).coerceIn(0f, 1f)
            }
        }

        /** Compress / roll the highlights (film-like shoulder). */
        fun rollHighlights(a: Float) = apply {
            for (i in 0..255) {
                val t = x[i]
                x[i] = (t - a * t * t * 0.45f).coerceIn(0f, 1f)
            }
        }

        /** Gamma correction. g>1 brightens mid-tones. */
        fun gamma(g: Float) = apply {
            for (i in 0..255) x[i] = x[i].toDouble().pow(1.0 / g).toFloat().coerceIn(0f, 1f)
        }

        /** Smooth S-curve (blend factor a in 0..1). */
        fun sCurve(a: Float) = apply {
            for (i in 0..255) {
                val t = x[i]
                val s = t * t * (3f - 2f * t)
                x[i] = (t + (s - t) * a).coerceIn(0f, 1f)
            }
        }

        /** Push shadows toward a color tint expressed as per-channel lift on the dark end. */
        fun shadowTint(channelGain: Float) = apply {
            for (i in 0..255) {
                val t = x[i]
                val shadow = (1f - t).coerceIn(0f, 1f)
                x[i] = (t + shadow * shadow * channelGain * 0.5f).coerceIn(0f, 1f)
            }
        }

        fun build(): IntArray = IntArray(256) { (x[it] * 255f).toInt().coerceIn(0, 255) }
    }
}
