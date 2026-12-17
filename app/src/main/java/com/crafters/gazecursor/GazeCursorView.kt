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
    var snapLabel: String? = null
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt(); textAlign = Paint.Align.CENTER; textSize = 13 * resources.displayMetrics.scaledDensity
        isFakeBoldText = true
    }
    var snapRect: RectF? = null
        set(v) { field = v; invalidate() }
    private var drawX = Float.NaN
    private var drawY = Float.NaN
    private val snapPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 3 * resources.displayMetrics.density; color = 0xFF22D3EE.toInt()
    }
    private val snapFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x3322D3EE }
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

    // Arrow pointer in dp units, tip at (0,0).
    private val pointerPath = android.graphics.Path().apply {
        moveTo(0f, 0f); lineTo(0f, 17f); lineTo(4.2f, 13.2f); lineTo(7f, 19.5f)
        lineTo(9.8f, 18.3f); lineTo(7f, 12f); lineTo(12.5f, 12f); close()
    }
    private val pointerFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = 0xFFFFFFFF.toInt() }
    private val pointerStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.4f; strokeJoin = Paint.Join.ROUND; color = 0xFF111827.toInt()
    }
    private val pointerShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 3.6f; strokeJoin = Paint.Join.ROUND; color = 0x55000000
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
        // GAIN is 1: the mapper already outputs true screen fractions (edges beyond the dots are extrapolated).
        val sx = ((0.5f + (nx - 0.5f) * sensitivity * CalibrationManager.GAIN_X + driftX) * w).coerceIn(0f, w)
        val sy = ((0.5f + (ny - 0.5f) * sensitivity * CalibrationManager.GAIN_Y + driftY) * h).coerceIn(0f, h)
        // Median of the last 5 samples kills sudden spikes/jumps, then a light average removes shake.
        medX.addLast(sx); medY.addLast(sy)
        if (medX.size > 5) { medX.removeFirst(); medY.removeFirst() }
        val mx = medX.sorted()[medX.size / 2]
        val my = medY.sorted()[medY.size / 2]
        avgX = if (avgX.isNaN()) mx else avgX + (mx - avgX) * 0.5f
        avgY = if (avgY.isNaN()) my else avgY + (my - avgY) * 0.5f
        val t = timeMs / 1000.0
        val tx = (fx.filter((avgX / h).toDouble(), t) * h).toFloat()
        val ty = (fy.filter((avgY / h).toDouble(), t) * h).toFloat()
        if (!hasPosition) {
            cx = tx
            cy = ty
            hasPosition = true
        } else {
            val ddx = tx - cx
            val ddy = ty - cy
            val d = hypot(ddx, ddy)
            // Small dead zone only: a big one makes the cursor permanently stop short of where you look.
            val dead = (1 + smoothing * 3) * dp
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

    private val medX = ArrayDeque<Float>()
    private val medY = ArrayDeque<Float>()
    private var avgX = Float.NaN
    private var avgY = Float.NaN

    fun hideCursor() {
        medX.clear(); medY.clear(); avgX = Float.NaN; avgY = Float.NaN
        hasPosition = false
        fx.reset()
        fy.reset()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val tgtX = snapX ?: this.cx
        val tgtY = snapY ?: this.cy
        if (drawX.isNaN()) { drawX = tgtX; drawY = tgtY }
        drawX += (tgtX - drawX) * 0.4f
        drawY += (tgtY - drawY) * 0.4f
        if (hypot(tgtX - drawX, tgtY - drawY) > 1f) postInvalidateOnAnimation() else { drawX = tgtX; drawY = tgtY }
        val cx = drawX
        val cy = drawY
        snapRect?.let {
            canvas.drawRoundRect(it, 10 * dp, 10 * dp, snapFill)
            canvas.drawRoundRect(it, 10 * dp, 10 * dp, snapPaint)
            snapLabel?.let { l -> canvas.drawText(l, it.centerX(), it.centerY() + labelPaint.textSize / 3f, labelPaint) }
        }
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
                canvas.drawCircle(cx, cy, 10 * dp, ringPaint)
            } else {
                if (dwellProgress > 0f) {
                    // blink progress ring, small, centered on the pointer tip
                    arcPaint.strokeWidth = 3 * dp
                    rect.set(cx - 14 * dp, cy - 14 * dp, cx + 14 * dp, cy + 14 * dp)
                    canvas.drawArc(rect, -90f, 360f * dwellProgress, false, arcPaint)
                }
                // small arrow pointer, tip exactly at the gaze point
                canvas.save()
                canvas.translate(cx, cy)
                canvas.scale(dp, dp)
                canvas.drawPath(pointerPath, pointerShadow)
                pointerFill.color = if (paused) 0xFF9CA3AF.toInt() else 0xFFFFFFFF.toInt()
                canvas.drawPath(pointerPath, pointerFill)
                canvas.drawPath(pointerPath, pointerStroke)
                canvas.restore()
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
