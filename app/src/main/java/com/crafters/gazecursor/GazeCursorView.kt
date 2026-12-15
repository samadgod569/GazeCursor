package com.crafters.gazecursor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import kotlin.math.hypot
import android.view.View

class GazeCursorView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var sensitivity = 1f

    val cursorX get() = cx
    val cursorY get() = cy
    val hasCursor get() = hasPosition

    var paused = false
        set(v) { field = v; invalidate() }

    var dwellProgress = 0f
        set(v) { field = v; invalidate() }

    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5 * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
        color = 0xFF4ADE80.toInt()
    }

    var arcColor = 0xFF4ADE80.toInt()
        set(v) { field = v; arcPaint.color = v }

    var trackingLost = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    var smoothing = 0.7f
        set(value) {
            field = value.coerceIn(0f, 1f)
            fx = makeFilter()
            fy = makeFilter()
            hasPosition = false
        }

    private val dp = resources.displayMetrics.density

    private fun makeFilter() = OneEuroFilter(1.5 - 1.38 * smoothing, 0.002)

    private var fx = makeFilter()
    private var fy = makeFilter()
    private var cx = 0f
    private var cy = 0f
    private var hasPosition = false

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF22D3EE.toInt() }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x5522D3EE }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3 * dp
        color = 0xFFF87171.toInt()
    }
    private val bannerBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xDDB91C1C.toInt() }
    private val bannerText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textSize = 16 * dp
        textAlign = Paint.Align.CENTER
    }
    private val rect = RectF()

    fun updateGaze(nx: Float, ny: Float, timeMs: Long) {
        if (width == 0 || height == 0) return
        val w = width.toFloat()
        val h = height.toFloat()
        val sx = ((0.5f + (nx - 0.5f) * sensitivity) * w).coerceIn(0f, w)
        val sy = ((0.5f + (ny - 0.5f) * sensitivity) * h).coerceIn(0f, h)
        val t = timeMs / 1000.0
        val tx = fx.filter(sx.toDouble(), t).toFloat()
        val ty = fy.filter(sy.toDouble(), t).toFloat()
        if (!hasPosition) {
            cx = tx
            cy = ty
            hasPosition = true
        } else {
            val ddx = tx - cx
            val ddy = ty - cy
            val d = hypot(ddx, ddy)
            val dead = smoothing * 36 * dp
            if (d > dead) {
                val k = (d - dead) / d
                cx += ddx * k
                cy += ddy * k
            }
        }
        cx = cx.coerceIn(0f, w)
        cy = cy.coerceIn(0f, h)
        invalidate()
    }

    fun hideCursor() {
        hasPosition = false
        fx.reset()
        fy.reset()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (hasPosition) {
            if (trackingLost) {
                canvas.drawCircle(cx, cy, 16 * dp, ringPaint)
            } else {
                canvas.drawCircle(cx, cy, 26 * dp, haloPaint)
                canvas.drawCircle(cx, cy, 10 * dp, if (paused) ringPaint else dotPaint)
                if (dwellProgress > 0f) {
                    rect.set(cx - 26 * dp, cy - 26 * dp, cx + 26 * dp, cy + 26 * dp)
                    canvas.drawArc(rect, -90f, 360f * dwellProgress, false, arcPaint)
                }
            }
        }
        if (trackingLost) {
            val label = context.getString(R.string.tracking_lost)
            val tw = bannerText.measureText(label)
            val top = height * 0.22f
            rect.set(width / 2f - tw / 2f - 16 * dp, top, width / 2f + tw / 2f + 16 * dp, top + 40 * dp)
            canvas.drawRoundRect(rect, 20 * dp, 20 * dp, bannerBg)
            canvas.drawText(label, width / 2f, top + 26 * dp, bannerText)
        }
    }
}
