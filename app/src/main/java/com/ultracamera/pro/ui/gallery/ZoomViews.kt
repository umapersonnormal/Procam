package com.ultracamera.pro.ui.gallery

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.max
import kotlin.math.min

/**
 * Pinch/double-tap zoomable image. When [compareBitmap] is set, the left part of the image (up
 * to a draggable divider) shows the "before" image and the right part the "after" image, both
 * drawn with the same transform so they stay pixel-aligned while zooming.
 */
class ZoomImageView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    var bitmap: Bitmap? = null
        set(v) { field = v; resetView(); invalidate() }
    var compareBitmap: Bitmap? = null
        set(v) { field = v; divider = 0.5f; invalidate() }
    var beforeLabel = "ANTES"
    var afterLabel = "DEPOIS"
    /** Extra text drawn in the corner (e.g. "ampliada"). */
    var badge: String? = null
        set(v) { field = v; invalidate() }

    private val matrix = Matrix()
    private var baseScale = 1f
    private var scale = 1f
    private var tx = 0f
    private var ty = 0f
    private var divider = 0.5f
    private var draggingDivider = false
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt(); strokeWidth = 3f * resources.displayMetrics.density }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt(); textSize = 13f * resources.displayMetrics.scaledDensity
        setShadowLayer(4f, 0f, 0f, 0xFF000000.toInt())
    }
    private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFC107.toInt() }

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            zoomAround(d.scaleFactor, d.focusX, d.focusY)
            return true
        }
    })

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (draggingDivider) return false
            tx -= dx; ty -= dy; clamp(); invalidate(); return true
        }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            val b = bitmap ?: return true
            // 1x (fit) -> 100% pixels -> fit
            val oneToOne = 1f / baseScale
            val target = if (scale < oneToOne * 0.95f) max(oneToOne, 2.5f) else 1f
            zoomAround(target / scale, e.x, e.y)
            if (b.width == 0) return true
            return true
        }
    })

    private fun resetView() {
        val b = bitmap ?: return
        if (width == 0 || height == 0) return
        baseScale = min(width.toFloat() / b.width, height.toFloat() / b.height)
        scale = 1f
        tx = (width - b.width * baseScale) / 2f
        ty = (height - b.height * baseScale) / 2f
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { resetView() }

    private fun zoomAround(f: Float, fx: Float, fy: Float) {
        val maxScale = max(8f, 2f / baseScale)
        val ns = (scale * f).coerceIn(1f, maxScale)
        val k = ns / scale
        tx = fx - (fx - tx) * k
        ty = fy - (fy - ty) * k
        scale = ns
        clamp()
        invalidate()
    }

    private fun clamp() {
        val b = bitmap ?: return
        val w = b.width * baseScale * scale
        val h = b.height * baseScale * scale
        tx = if (w <= width) (width - w) / 2f else tx.coerceIn(width - w, 0f)
        ty = if (h <= height) (height - h) / 2f else ty.coerceIn(height - h, 0f)
    }

    /** Fraction of the source image (0..1) visible at the view centre: used for the zoom label. */
    val zoomPercent: Int get() = ((baseScale * scale) * 100).toInt()

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (compareBitmap != null) {
            val dx = event.x - divider * width
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> draggingDivider = kotlin.math.abs(dx) < 48 * resources.displayMetrics.density
                MotionEvent.ACTION_MOVE -> if (draggingDivider) { divider = (event.x / width).coerceIn(0f, 1f); invalidate(); return true }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> draggingDivider = false
            }
            if (draggingDivider) return true
        }
        scaleDetector.onTouchEvent(event)
        if (!scaleDetector.isInProgress) gestures.onTouchEvent(event)
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val b = bitmap ?: return
        if (baseScale == 1f && scale == 1f && (b.width > width || b.height > height)) resetView()
        val s = baseScale * scale
        matrix.reset()
        matrix.postScale(s, s)
        matrix.postTranslate(tx, ty)
        val before = compareBitmap
        if (before == null) {
            canvas.drawBitmap(b, matrix, paint)
        } else {
            val x = divider * width
            canvas.save()
            canvas.clipRect(0f, 0f, x, height.toFloat())
            // The "before" image may have a different pixel size: map it onto the same rect.
            val m2 = Matrix()
            m2.setRectToRect(RectF(0f, 0f, before.width.toFloat(), before.height.toFloat()),
                RectF(0f, 0f, b.width.toFloat(), b.height.toFloat()), Matrix.ScaleToFit.FILL)
            m2.postConcat(matrix)
            canvas.drawBitmap(before, m2, paint)
            canvas.restore()
            canvas.save()
            canvas.clipRect(x, 0f, width.toFloat(), height.toFloat())
            canvas.drawBitmap(b, matrix, paint)
            canvas.restore()
            canvas.drawLine(x, 0f, x, height.toFloat(), linePaint)
            canvas.drawCircle(x, height / 2f, 14f * resources.displayMetrics.density, knobPaint)
            val pad = 12f * resources.displayMetrics.density
            canvas.drawText(beforeLabel, pad, pad * 3, textPaint)
            canvas.drawText(afterLabel, width - pad - textPaint.measureText(afterLabel), pad * 3, textPaint)
        }
        badge?.let {
            val pad = 12f * resources.displayMetrics.density
            canvas.drawText(it, pad, height - pad, textPaint)
        }
    }
}
