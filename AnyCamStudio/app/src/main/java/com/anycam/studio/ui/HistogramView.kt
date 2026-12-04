package com.anycam.studio.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.max

/**
 * Compact RGB histogram overlay drawn above the preview.
 * Data is supplied as three 256-bin arrays; drawing is cheap and allocation-free.
 */
class HistogramView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private var rData: IntArray? = null
    private var gData: IntArray? = null
    private var bData: IntArray? = null

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xB3000000.toInt()
    }
    private val rPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.RED
        alpha = 120
        style = Paint.Style.FILL
        isDither = true
    }
    private val gPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.GREEN
        alpha = 120
        style = Paint.Style.FILL
        isDither = true
    }
    private val bPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLUE
        alpha = 150
        style = Paint.Style.FILL
        isDither = true
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x33FFFFFF
        strokeWidth = 1f
        style = Paint.Style.STROKE
    }
    private val path = Path()
    private val rect = RectF()

    fun setData(r: IntArray, g: IntArray, b: IntArray) {
        rData = r
        gData = g
        bData = b
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val pad = 8f
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, 10f, 10f, bgPaint)
        if (rData == null || gData == null || bData == null) return

        // Light vertical guides at quarters.
        for (i in 1..3) {
            val x = pad + (w - 2 * pad) * i / 4f
            canvas.drawLine(x, 6f, x, h - 6f, gridPaint)
        }

        val innerW = w - 2 * pad
        val innerH = h - 12f
        var maxVal = 1
        val r = rData!!
        val g = gData!!
        val b = bData!!
        for (i in 1 until 255) { // ignore pure black/white spikes at the ends
            maxVal = max(maxVal, max(r[i], max(g[i], b[i])))
        }
        val invMax = 1f / maxVal.toFloat()

        drawChannel(canvas, r, innerW, innerH, invMax, pad, rPaint)
        drawChannel(canvas, g, innerW, innerH, invMax, pad, gPaint)
        drawChannel(canvas, b, innerW, innerH, invMax, pad, bPaint)
    }

    private fun drawChannel(
        canvas: Canvas,
        data: IntArray,
        innerW: Float,
        innerH: Float,
        invMax: Float,
        pad: Float,
        paint: Paint,
    ) {
        val baseY = height.toFloat() - 6f
        path.reset()
        path.moveTo(pad, baseY)
        for (i in 0 until 256) {
            val x = pad + innerW * i / 255f
            val v = (data[i] * invMax).coerceIn(0f, 1f)
            path.lineTo(x, baseY - innerH * v)
        }
        path.lineTo(pad + innerW, baseY)
        path.close()
        canvas.drawPath(path, paint)
    }
}
