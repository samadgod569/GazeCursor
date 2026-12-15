package com.crafters.gazecursor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

class GazeCursorView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var sensitivity = 1f

    var trackingLost = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private val dp = resources.displayMetrics.density
    private val fx = OneEuroFilter(0.8, 0.006)
    private val fy = OneEuroFilter(0.8, 0.006)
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
        cx = fx.filter(sx.toDouble(), t).toFloat().coerceIn(0f, w)
        cy = fy.filter(sy.toDouble(), t).toFloat().coerceIn(0f, h)
        hasPosition = true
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
                canvas.drawCircle(cx, cy, 10 * dp, dotPaint)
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
