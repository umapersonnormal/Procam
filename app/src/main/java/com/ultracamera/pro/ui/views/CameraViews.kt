package com.ultracamera.pro.ui.views

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.ultracamera.pro.R
import com.ultracamera.pro.settings.GridType
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

private fun Context.dp(v: Float) = v * resources.displayMetrics.density

/** TextureView that keeps a given aspect ratio (fit inside the parent). */
class AutoFitTextureView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : TextureView(context, attrs) {
    private var ratioW = 3
    private var ratioH = 4

    /** Aspect in *view* orientation (portrait: width < height). */
    fun setAspectRatio(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        ratioW = w; ratioH = h
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        if (w * ratioH > h * ratioW) setMeasuredDimension(h * ratioW / ratioH, h)
        else setMeasuredDimension(w, w * ratioH / ratioW)
    }
}

/** Large shutter button with press animation, busy ring and progress. */
class ShutterButton @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Color.WHITE; strokeWidth = context.dp(4f) }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val prog = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = ContextCompat.getColor(context, R.color.accent); strokeWidth = context.dp(4f); strokeCap = Paint.Cap.ROUND
    }
    private var scale = 1f
    var progress: Float = -1f
        set(v) { field = v; invalidate() }
    var accent: Int = Color.WHITE
        set(v) { field = v; fill.color = v; invalidate() }
    var busy = false
        set(v) { field = v; alpha = if (v) 0.6f else 1f }

    init {
        isClickable = true
        contentDescription = "Disparar"
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> animateScale(0.86f)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> animateScale(1f)
        }
        return super.onTouchEvent(e)
    }

    private fun animateScale(to: Float) {
        ValueAnimator.ofFloat(scale, to).apply {
            duration = 90
            addUpdateListener { scale = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = min(width, height) / 2f - ring.strokeWidth
        c.drawCircle(cx, cy, r, ring)
        c.drawCircle(cx, cy, (r - context.dp(6f)) * scale, fill)
        if (progress in 0f..1f) {
            val o = RectF(cx - r, cy - r, cx + r, cy + r)
            c.drawArc(o, -90f, 360f * progress, false, prog)
        }
    }
}

/**
 * Horizontal ruler dial (Samsung-Pro style). Values are an ordered list; drag/fling to change.
 */
class DialView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xAAFFFFFF.toInt(); strokeWidth = context.dp(1.2f) }
    private val major = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; strokeWidth = context.dp(2f) }
    private val center = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ContextCompat.getColor(context, R.color.accent); strokeWidth = context.dp(3f) }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = context.dp(11f); textAlign = Paint.Align.CENTER }
    private val spacing = context.dp(14f)
    private var labels: List<String> = emptyList()
    private var majorEvery = 3
    private var offset = 0f // in pixels, 0 = index 0 at centre
    private var lastX = 0f
    private var lastIndex = -1
    var onChanged: ((Int) -> Unit)? = null

    fun setValues(labels: List<String>, index: Int, majorEvery: Int = 3) {
        this.labels = labels
        this.majorEvery = max(1, majorEvery)
        offset = index.coerceIn(0, max(0, labels.size - 1)) * spacing
        lastIndex = index
        invalidate()
    }

    val index get() = (offset / spacing).roundToInt().coerceIn(0, max(0, labels.size - 1))

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { lastX = e.x; parent.requestDisallowInterceptTouchEvent(true) }
            MotionEvent.ACTION_MOVE -> {
                offset = (offset - (e.x - lastX)).coerceIn(0f, max(0, labels.size - 1) * spacing)
                lastX = e.x
                val i = index
                if (i != lastIndex) {
                    lastIndex = i
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    onChanged?.invoke(i)
                }
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val target = index * spacing
                ValueAnimator.ofFloat(offset, target).apply {
                    duration = 120
                    interpolator = DecelerateInterpolator()
                    addUpdateListener { offset = it.animatedValue as Float; invalidate() }
                    start()
                }
            }
        }
        return true
    }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        val h = height.toFloat()
        val first = max(0, ((offset - cx) / spacing).toInt() - 1)
        val last = min(labels.size - 1, ((offset + cx) / spacing).toInt() + 1)
        for (i in first..last) {
            val x = cx + i * spacing - offset
            val isMajor = i % majorEvery == 0
            val fade = 1f - min(1f, abs(x - cx) / cx)
            val p = if (isMajor) major else tick
            p.alpha = (80 + 175 * fade).toInt()
            val th = if (isMajor) h * 0.32f else h * 0.18f
            c.drawLine(x, h * 0.62f - th, x, h * 0.62f, p)
            if (isMajor) {
                text.alpha = (60 + 195 * fade).toInt()
                c.drawText(labels[i], x, h * 0.92f, text)
            }
        }
        c.drawLine(cx, h * 0.12f, cx, h * 0.66f, center)
    }
}

/** Live luminance + RGB histogram. */
class HistogramView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val bg = Paint().apply { color = 0x88000000.toInt() }
    private val lum = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xDDFFFFFF.toInt(); style = Paint.Style.FILL }
    private val rP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x88FF4040.toInt(); style = Paint.Style.STROKE; strokeWidth = context.dp(1f) }
    private val gP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x8840FF40.toInt(); style = Paint.Style.STROKE; strokeWidth = context.dp(1f) }
    private val bP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x884080FF.toInt(); style = Paint.Style.STROKE; strokeWidth = context.dp(1f) }
    private val clip = Paint().apply { color = 0xFFFF3030.toInt() }
    private var hY: IntArray? = null
    private var hR: IntArray? = null
    private var hG: IntArray? = null
    private var hB: IntArray? = null

    fun setHistograms(y: IntArray, r: IntArray, g: IntArray, b: IntArray) {
        hY = y; hR = r; hG = g; hB = b
        postInvalidate()
    }

    override fun onDraw(c: Canvas) {
        c.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), context.dp(6f), context.dp(6f), bg)
        val y = hY ?: return
        val maxV = max(1, (1 until 255).maxOf { y[it] })
        fun path(h: IntArray, fillIt: Boolean): Path {
            val p = Path()
            p.moveTo(0f, height.toFloat())
            for (i in 0 until 256) {
                val x = i / 255f * width
                val v = min(1f, h[i].toFloat() / maxV)
                p.lineTo(x, height - v * height * 0.92f)
            }
            if (fillIt) { p.lineTo(width.toFloat(), height.toFloat()); p.close() }
            return p
        }
        c.drawPath(path(y, true), lum)
        hR?.let { c.drawPath(path(it, false), rP) }
        hG?.let { c.drawPath(path(it, false), gP) }
        hB?.let { c.drawPath(path(it, false), bP) }
        val total = y.sum().toFloat().coerceAtLeast(1f)
        if ((y[255] + y[254]) / total > 0.01f) c.drawRect(width - context.dp(4f), 0f, width.toFloat(), height.toFloat(), clip)
        if ((y[0] + y[1]) / total > 0.05f) c.drawRect(0f, 0f, context.dp(4f), height.toFloat(), clip)
    }
}

/**
 * Viewfinder overlay: composition grid, electronic level, focus/metering reticle, zebra stripes
 * over clipped highlights and focus-peaking highlights (both computed from the live preview).
 */
class OverlayView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val gridP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66FFFFFF; strokeWidth = context.dp(0.8f) }
    private val levelP = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = context.dp(2f); color = Color.WHITE }
    private val focusP = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = context.dp(1.6f); color = ContextCompat.getColor(context, R.color.accent) }
    private val lockP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ContextCompat.getColor(context, R.color.accent); textSize = context.dp(12f); textAlign = Paint.Align.CENTER }
    private val bmpP = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dash = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x55FFFFFF; strokeWidth = context.dp(1f); pathEffect = DashPathEffect(floatArrayOf(10f, 8f), 0f) }

    var grid: GridType = GridType.THIRDS; set(v) { field = v; invalidate() }
    var showLevel = true; set(v) { field = v; invalidate() }
    var rollDeg = 0f
    var pitchDeg = 0f
    /** Device orientation (0/90/180/270) to draw the level relative to the held orientation. */
    var deviceRotation = 0
    private var focusPoint: PointF? = null
    private var focusAlpha = 0f
    private var focusLocked = false
    var lockText: String? = null; set(v) { field = v; invalidate() }
    private var zebra: Bitmap? = null
    private var peaking: Bitmap? = null

    fun setLevel(roll: Float, pitch: Float) {
        rollDeg = roll; pitchDeg = pitch
        if (showLevel) postInvalidateOnAnimation()
    }

    fun showFocus(x: Float, y: Float, locked: Boolean) {
        focusPoint = PointF(x, y)
        focusLocked = locked
        ValueAnimator.ofFloat(1f, if (locked) 1f else 0f).apply {
            duration = if (locked) 1 else 1800
            startDelay = if (locked) 0 else 700
            addUpdateListener { focusAlpha = it.animatedValue as Float; invalidate() }
            start()
        }
        focusAlpha = 1f
        invalidate()
    }

    fun hideFocus() { focusPoint = null; invalidate() }

    fun setAnalysisOverlays(zebra: Bitmap?, peaking: Bitmap?) {
        this.zebra = zebra
        this.peaking = peaking
        postInvalidate()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        peaking?.let { c.drawBitmap(it, null, RectF(0f, 0f, w, h), bmpP) }
        zebra?.let { c.drawBitmap(it, null, RectF(0f, 0f, w, h), bmpP) }
        when (grid) {
            GridType.THIRDS -> lines(c, 1f / 3, 2f / 3)
            GridType.PHI -> lines(c, 0.382f, 0.618f)
            GridType.SQUARE -> {
                val s = w / 4
                var x = s; while (x < w) { c.drawLine(x, 0f, x, h, gridP); x += s }
                var y = s; while (y < h) { c.drawLine(0f, y, w, y, gridP); y += s }
            }
            GridType.DIAGONAL -> {
                lines(c, 1f / 3, 2f / 3)
                c.drawLine(0f, 0f, w, h, dash); c.drawLine(w, 0f, 0f, h, dash)
            }
            GridType.NONE -> {}
        }
        if (showLevel) drawLevel(c, w, h)
        val fp = focusPoint
        if (fp != null && focusAlpha > 0f) {
            focusP.alpha = (255 * focusAlpha).toInt()
            val r = context.dp(36f)
            c.drawRect(fp.x - r, fp.y - r, fp.x + r, fp.y + r, focusP)
            val t = context.dp(8f)
            c.drawLine(fp.x, fp.y - r, fp.x, fp.y - r + t, focusP)
            c.drawLine(fp.x, fp.y + r, fp.x, fp.y + r - t, focusP)
            c.drawLine(fp.x - r, fp.y, fp.x - r + t, fp.y, focusP)
            c.drawLine(fp.x + r, fp.y, fp.x + r - t, fp.y, focusP)
        }
        lockText?.let { c.drawText(it, w / 2, context.dp(26f), lockP) }
    }

    private fun lines(c: Canvas, a: Float, b: Float) {
        val w = width.toFloat()
        val h = height.toFloat()
        c.drawLine(w * a, 0f, w * a, h, gridP); c.drawLine(w * b, 0f, w * b, h, gridP)
        c.drawLine(0f, h * a, w, h * a, gridP); c.drawLine(0f, h * b, w, h * b, gridP)
    }

    private fun drawLevel(c: Canvas, w: Float, h: Float) {
        // Angle of the horizon relative to the held orientation.
        var a = rollDeg + deviceRotation
        while (a > 180) a -= 360
        while (a < -180) a += 360
        if (abs(a) > 45) a = (a - 90 * (a / 90).roundToInt())
        val level = abs(a) < 1f
        levelP.color = if (level) ContextCompat.getColor(context, R.color.ok) else Color.WHITE
        val cx = w / 2
        val cy = h / 2
        val len = w * 0.18f
        val rad = Math.toRadians(-a.toDouble())
        val dx = (cos(rad) * len).toFloat()
        val dy = (sin(rad) * len).toFloat()
        c.drawLine(cx - dx, cy - dy, cx + dx, cy + dy, levelP)
        c.drawLine(cx - len * 1.4f, cy, cx - len * 1.15f, cy, levelP)
        c.drawLine(cx + len * 1.15f, cy, cx + len * 1.4f, cy, levelP)
        // Pitch bubble (top-down shooting aid).
        if (abs(pitchDeg) > 60) {
            val bubble = Paint(levelP).apply { style = Paint.Style.STROKE }
            c.drawCircle(cx, cy, context.dp(10f), bubble)
        }
    }
}

/** Horizontally scrolling mode carousel with centred selection. */
class ModeSelectorView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : HorizontalScrollView(context, attrs) {
    private val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    private val items = ArrayList<TextView>()
    var selected = 0; private set
    var onSelected: ((Int) -> Unit)? = null

    init {
        isHorizontalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
        addView(row)
    }

    fun setModes(labels: List<String>, selectedIndex: Int) {
        row.removeAllViews()
        items.clear()
        labels.forEachIndexed { i, l ->
            val tv = TextView(context).apply {
                text = l.uppercase()
                textSize = 13f
                letterSpacing = 0.06f
                setPadding(context.dp(12f).toInt(), context.dp(8f).toInt(), context.dp(12f).toInt(), context.dp(8f).toInt())
                setOnClickListener { select(i, true) }
            }
            items += tv
            row.addView(tv)
        }
        post {
            val pad = width / 2
            row.setPadding(pad - (items.firstOrNull()?.width ?: 0) / 2, 0, pad - (items.lastOrNull()?.width ?: 0) / 2, 0)
            select(selectedIndex, false, smooth = false)
        }
    }

    fun select(i: Int, notify: Boolean, smooth: Boolean = true) {
        if (i !in items.indices) return
        selected = i
        items.forEachIndexed { k, tv ->
            tv.setTextColor(if (k == i) ContextCompat.getColor(context, R.color.accent) else 0xCCFFFFFF.toInt())
            tv.paint.isFakeBoldText = k == i
            tv.invalidate()
        }
        val tv = items[i]
        val target = tv.left + tv.width / 2 - width / 2
        if (smooth) smoothScrollTo(target, 0) else scrollTo(target, 0)
        if (notify) onSelected?.invoke(i)
    }

    private var downX = 0f

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) downX = ev.x
        val r = super.onTouchEvent(ev)
        if (ev.actionMasked == MotionEvent.ACTION_UP && abs(ev.x - downX) > context.dp(12f)) {
            // Snap to the item nearest the centre after a drag.
            postDelayed({
                val centre = scrollX + width / 2
                val nearest = items.indices.minByOrNull { abs(items[it].left + items[it].width / 2 - centre) } ?: selected
                select(nearest, nearest != selected)
            }, 180)
        }
        return r
    }
}
