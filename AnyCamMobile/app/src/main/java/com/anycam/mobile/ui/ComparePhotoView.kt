package com.anycam.mobile.ui

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import com.github.chrisbanes.photoview.PhotoView

/**
 * PhotoView subclass that adds a **long-press-to-compare** gesture on top of
 * PhotoView's built-in pinch-to-zoom.
 *
 * Behaviour:
 *   - Single-finger DOWN starts a 500ms timer.
 *   - If the timer fires before any MOVE beyond touch slop / POINTER_DOWN / UP,
 *     [onCompareStart] is invoked.
 *   - On UP / CANCEL, if compare is active, [onCompareEnd] is invoked.
 *   - A second finger down (POINTER_DOWN) cancels any pending or active compare
 *     and lets PhotoView's pinch-to-zoom take over.
 *   - MOVE beyond touch slop cancels the pending timer (so single-finger pan
 *     doesn't trigger compare).
 *
 * Important: we observe events via [dispatchTouchEvent] and always call super
 * so PhotoViewAttacher's gesture handling still runs normally.
 */
class ComparePhotoView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : PhotoView(context, attrs) {

    /** Called when the long-press compare gesture activates. */
    var onCompareStart: (() -> Unit)? = null

    /** Called when the long-press compare gesture ends (finger lifted). */
    var onCompareEnd: (() -> Unit)? = null

    /** Long-press duration before compare activates. Default 500ms (system standard). */
    var compareHoldDurationMs: Long = 500L

    private val touchSlop: Int = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var pointerCount = 0
    private var compareActive = false
    private var pendingCompare: Runnable? = null

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pointerCount = 1
                downX = event.x
                downY = event.y
                scheduleCompare()
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                pointerCount++
                // Multi-touch: cancel pending + active compare so pinch can proceed.
                cancelPendingCompare()
                if (compareActive) {
                    compareActive = false
                    onCompareEnd?.invoke()
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                pointerCount--
            }
            MotionEvent.ACTION_MOVE -> {
                if (pointerCount <= 1 && pendingCompare != null) {
                    val dx = event.x - downX
                    val dy = event.y - downY
                    if (dx * dx + dy * dy > touchSlop * touchSlop) {
                        cancelPendingCompare()
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                cancelPendingCompare()
                if (compareActive) {
                    compareActive = false
                    onCompareEnd?.invoke()
                }
                pointerCount = 0
            }
        }
        return super.dispatchTouchEvent(event)
    }

    private fun scheduleCompare() {
        cancelPendingCompare()
        val r = Runnable {
            if (pointerCount == 1) {
                compareActive = true
                onCompareStart?.invoke()
            }
        }
        pendingCompare = r
        postDelayed(r, compareHoldDurationMs)
    }

    private fun cancelPendingCompare() {
        pendingCompare?.let { removeCallbacks(it) }
        pendingCompare = null
    }

    override fun onDetachedFromWindow() {
        cancelPendingCompare()
        compareActive = false
        super.onDetachedFromWindow()
    }
}
