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

    /** Learned screen-space correction (fraction of screen size), nudged by dwell hits / recalibration. */
    var driftX = 0f
    var driftY = 0f
    /** Draws a recalibration dot at the screen center. */
    var recalTarget = false
        set(v) { field = v; invalidate() }

    /** Move the learned offset so a gaze at (gx,gy) would have landed on (tx,ty). */
    fun nudgeDrift(gx: Float, gy: Float, tx: Float, ty: Float, rate: Float, limit: Float) {
        if (width == 0 || height == 0) return
        driftX = (driftX + rate * (tx - gx) / width).coerceIn(-limit, limit)
        driftY = (driftY + rate * (ty - gy) / height).coerceIn(-limit, limit)
    }

    /** When set, the cursor is drawn locked on this snapped target point. */
    var snapX: Float? = null
    var snapY: Float? = null
    /** Zoom picker: enlarged candidate boxes (screen coords) and the one under gaze (-1 = none). */
    var zoomBoxes: List<RectF>? = null
        set(v) { field = v; invalidate() }
    var zoomSel = -1
    private val dimPaint = Paint().apply { color = 0xB3000000.toInt() }
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF334155.toInt() }
    private val boxSelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF0E7490.toInt() }
    private val boxStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2 * resources.displayMetrics.density; color = 0xFFFFFFFF.toInt()
    }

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

    // Filters work in units of "screen heights" so the speed-adaptive part behaves the same on every phone.
    private fun makeFilter() = OneEuroFilter(2.2 - 1.9 * smoothing, 14.0, 3.0)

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
        // GAIN_X/Y stretch the calibrated dot range (12%..88%) to the full screen edge to edge.
        val sx = ((0.5f + (nx - 0.5f) * sensitivity * CalibrationManager.GAIN_X + driftX) * w).coerceIn(0f, w)
        val sy = ((0.5f + (ny - 0.5f) * sensitivity * CalibrationManager.GAIN_Y + driftY) * h).coerceIn(0f, h)
        val t = timeMs / 1000.0
        val tx = (fx.filter((sx / h).toDouble(), t) * h).toFloat()
        val ty = (fy.filter((sy / h).toDouble(), t) * h).toFloat()
        if (!hasPosition) {
            cx = tx
            cy = ty
            hasPosition = true
        } else {
            val ddx = tx - cx
            val ddy = ty - cy
            val d = hypot(ddx, ddy)
            val dead = smoothing * 10 * dp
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
        val cx = snapX ?: this.cx
        val cy = snapY ?: this.cy
        if (recalTarget) {
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dimPaint)
            canvas.drawCircle(width / 2f, height / 2f, 22 * dp, boxStroke)
            canvas.drawCircle(width / 2f, height / 2f, 7 * dp, dotPaint)
        }
        zoomBoxes?.let { boxes ->
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dimPaint)
            boxes.forEachIndexed { i, b ->
                canvas.drawRoundRect(b, 8 * dp, 8 * dp, if (i == zoomSel) boxSelPaint else boxPaint)
                canvas.drawRoundRect(b, 8 * dp, 8 * dp, boxStroke)
            }
        }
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
