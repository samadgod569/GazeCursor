package com.crafters.gazecursor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

class CalibrationView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val dp = resources.displayMetrics.density
    private var tx = 0.5f
    private var ty = 0.5f
    private var progress = 0f
    private var settling = true
    private var title = ""
    private var hint: String? = null

    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 3 * dp; color = 0x88FFFFFF.toInt()
    }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 5 * dp; color = 0xFF22C55E.toInt()
        strokeCap = Paint.Cap.ROUND
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt(); textSize = 18 * dp; textAlign = Paint.Align.CENTER
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFBBF24.toInt(); textSize = 15 * dp; textAlign = Paint.Align.CENTER
    }
    private val oval = RectF()
    private val centerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF000000.toInt() }

    fun setTarget(nx: Float, ny: Float, label: String) {
        tx = nx; ty = ny; title = label; progress = 0f; settling = true; hint = null
        invalidate()
    }

    fun setState(pointProgress: Float, isSettling: Boolean, hintText: String?) {
        progress = pointProgress; settling = isSettling; hint = hintText
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(0x77000000)
        val x = tx * width
        val y = ty * height
        val r = 30 * dp
        canvas.drawCircle(x, y, r, ring)
        oval.set(x - r, y - r, x + r, y + r)
        if (progress > 0f) canvas.drawArc(oval, -90f, 360f * progress, false, arc)
        dot.color = if (settling) 0xFFF59E0B.toInt() else 0xFF22C55E.toInt()
        canvas.drawCircle(x, y, 9 * dp, dot)
        canvas.drawCircle(x, y, 2 * dp, centerPaint)

        val cy = height * 0.33f
        canvas.drawText(title, width / 2f, cy, text)
        canvas.drawText(
            if (settling) context.getString(R.string.cal_look_at_dot)
            else context.getString(R.string.cal_hold_steady),
            width / 2f, cy + 26 * dp, text
        )
        hint?.let { canvas.drawText(it, width / 2f, cy + 52 * dp, hintPaint) }
    }
}
