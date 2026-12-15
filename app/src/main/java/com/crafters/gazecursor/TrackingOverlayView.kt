package com.crafters.gazecursor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.hypot
import kotlin.math.max

class TrackingOverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    companion object {
        private val RIGHT_EYE = intArrayOf(33, 7, 163, 144, 145, 153, 154, 155, 133, 173, 157, 158, 159, 160, 161, 246)
        private val LEFT_EYE = intArrayOf(362, 382, 381, 380, 374, 373, 390, 249, 263, 466, 388, 387, 386, 385, 384, 398)
        private val EYES = RIGHT_EYE + LEFT_EYE
        private val IRIS = intArrayOf(468, 469, 470, 471, 472, 473, 474, 475, 476, 477)
        private const val MESH_COUNT = 468
    }

    private val dp = resources.displayMetrics.density
    private var frame: TrackingFrame? = null

    private val meshBuf = FloatArray(MESH_COUNT * 2)
    private val eyeBuf = FloatArray(EYES.size * 2)
    private val irisBuf = FloatArray(IRIS.size * 2)

    private val meshPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x99FFFFFF.toInt(); strokeWidth = 1.5f * dp; strokeCap = Paint.Cap.ROUND
    }
    private val eyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF22C55E.toInt(); strokeWidth = 3f * dp; strokeCap = Paint.Cap.ROUND
    }
    private val irisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFACC15.toInt(); strokeWidth = 2f * dp; style = Paint.Style.STROKE
    }
    private val irisDot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFEF4444.toInt() }

    fun update(f: TrackingFrame?) {
        frame = f
        invalidate()
    }

    fun clear() = update(null)

    override fun onDraw(canvas: Canvas) {
        val f = frame ?: return
        val pts = f.points ?: return
        if (f.imageWidth <= 0 || f.imageHeight <= 0 || pts.size < 478 * 2) return

        val iw = f.imageWidth.toFloat()
        val ih = f.imageHeight.toFloat()
        val scale = max(width / iw, height / ih)
        val dx = (width - iw * scale) / 2f
        val dy = (height - ih * scale) / 2f

        for (i in 0 until MESH_COUNT) {
            meshBuf[i * 2] = (1f - pts[i * 2]) * iw * scale + dx
            meshBuf[i * 2 + 1] = pts[i * 2 + 1] * ih * scale + dy
        }
        canvas.drawPoints(meshBuf, meshPaint)

        for ((k, idx) in EYES.withIndex()) {
            eyeBuf[k * 2] = (1f - pts[idx * 2]) * iw * scale + dx
            eyeBuf[k * 2 + 1] = pts[idx * 2 + 1] * ih * scale + dy
        }
        canvas.drawPoints(eyeBuf, eyePaint)

        for ((k, idx) in IRIS.withIndex()) {
            irisBuf[k * 2] = (1f - pts[idx * 2]) * iw * scale + dx
            irisBuf[k * 2 + 1] = pts[idx * 2 + 1] * ih * scale + dy
        }
        for (e in 0..1) {
            val o = e * 5
            val cxp = irisBuf[o * 2]
            val cyp = irisBuf[o * 2 + 1]
            var rad = 0f
            for (j in 1..4) rad += hypot(irisBuf[(o + j) * 2] - cxp, irisBuf[(o + j) * 2 + 1] - cyp)
            rad /= 4f
            canvas.drawCircle(cxp, cyp, rad, irisPaint)
            canvas.drawCircle(cxp, cyp, 2.5f * dp, irisDot)
        }
    }
}
