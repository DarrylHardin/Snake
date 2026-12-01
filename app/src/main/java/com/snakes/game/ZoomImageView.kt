package com.snakes.game

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView
import kotlin.math.abs
import kotlin.math.min

/**
 * Photo view with pinch-zoom, double-tap zoom and panning.
 * When not zoomed in, a horizontal swipe calls [onSwipe] (+1 = next, -1 = previous).
 */
class ZoomImageView(ctx: Context, attrs: AttributeSet?) : AppCompatImageView(ctx, attrs) {
    var onSwipe: ((Int) -> Unit)? = null
    var onTap: (() -> Unit)? = null

    private val current = Matrix()
    private var zoom = 1f
    private val rect = RectF()

    private val scaler = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val target = (zoom * detector.scaleFactor).coerceIn(1f, 6f)
            val f = target / zoom
            zoom = target
            current.postScale(f, f, detector.focusX, detector.focusY)
            if (zoom <= 1.01f) fit() else settle()
            return true
        }
    })

    private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            onTap?.invoke()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (zoom > 1.05f) {
                fit()
            } else {
                val f = 2.5f
                zoom = f
                current.postScale(f, f, e.x, e.y)
                settle()
            }
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if (zoom > 1.01f) {
                current.postTranslate(-distanceX, -distanceY)
                settle()
            }
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            if (zoom <= 1.01f && abs(velocityX) > abs(velocityY) && abs(velocityX) > 600f) {
                onSwipe?.invoke(if (velocityX < 0) 1 else -1)
                return true
            }
            return false
        }
    })

    init {
        scaleType = ScaleType.MATRIX
    }

    fun show(bitmap: Bitmap?) {
        setImageBitmap(bitmap)
        post { fit() }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        fit()
    }

    /** Whole photo visible, centered. */
    private fun fit() {
        val d = drawable ?: return
        val vw = width.toFloat()
        val vh = height.toFloat()
        val dw = d.intrinsicWidth.toFloat()
        val dh = d.intrinsicHeight.toFloat()
        if (vw <= 0f || vh <= 0f || dw <= 0f || dh <= 0f) return
        val s = min(vw / dw, vh / dh)
        current.reset()
        current.postScale(s, s)
        current.postTranslate((vw - dw * s) / 2f, (vh - dh * s) / 2f)
        zoom = 1f
        imageMatrix = current
    }

    /** Keeps the zoomed photo from sliding off-screen. */
    private fun settle() {
        val d = drawable ?: return
        rect.set(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
        current.mapRect(rect)
        val vw = width.toFloat()
        val vh = height.toFloat()
        val dx = when {
            rect.width() <= vw -> (vw - rect.width()) / 2f - rect.left
            rect.left > 0f -> -rect.left
            rect.right < vw -> vw - rect.right
            else -> 0f
        }
        val dy = when {
            rect.height() <= vh -> (vh - rect.height()) / 2f - rect.top
            rect.top > 0f -> -rect.top
            rect.bottom < vh -> vh - rect.bottom
            else -> 0f
        }
        current.postTranslate(dx, dy)
        imageMatrix = current
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaler.onTouchEvent(event)
        if (!scaler.isInProgress) gestures.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
        return true
    }

    override fun performClick(): Boolean = super.performClick()
}
