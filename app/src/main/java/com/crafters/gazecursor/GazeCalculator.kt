package com.crafters.gazecursor

import com.google.mediapipe.tasks.components.containers.NormalizedLandmark
import kotlin.math.abs
import kotlin.math.hypot

class GazeCalculator {

    companion object {

        private const val R_LEFT = 33
        private const val R_RIGHT = 133
        private const val R_UP = 159
        private const val R_LO = 145
        private const val R_IRIS = 468

        private const val L_LEFT = 362
        private const val L_RIGHT = 263
        private const val L_UP = 386
        private const val L_LO = 374
        private const val L_IRIS = 473

        private const val NOSE = 1
        private const val CHEEK_A = 234
        private const val CHEEK_B = 454
        private const val FOREHEAD = 10
        private const val CHIN = 152

        const val MIN_OPENNESS = 0.13f
        const val MAX_ABS_YAW = 0.35f
        const val MIN_FACE_SIZE = 0.15f
    }

    fun compute(lm: List<NormalizedLandmark>, w: Int, h: Int): GazeFeatures? {
        if (lm.size < 478 || w <= 0 || h <= 0) return null
        val fw = w.toFloat()
        val fh = h.toFloat()

        val right = eye(lm, fw, fh, R_LEFT, R_RIGHT, R_UP, R_LO, R_IRIS) ?: return null
        val left = eye(lm, fw, fh, L_LEFT, L_RIGHT, L_UP, L_LO, L_IRIS) ?: return null

        val u = (right[0] + left[0]) / 2f
        val v = (right[1] + left[1]) / 2f
        val r = (right[2] + left[2]) / 2f
        val openness = (right[3] + left[3]) / 2f
        val minOpen = minOf(right[3], left[3])

        val noseX = lm[NOSE].x() * fw
        val noseY = lm[NOSE].y() * fh
        val cheekAx = lm[CHEEK_A].x() * fw
        val cheekBx = lm[CHEEK_B].x() * fw
        val faceW = abs(cheekBx - cheekAx)
        val foreY = lm[FOREHEAD].y() * fh
        val chinY = lm[CHIN].y() * fh
        val faceH = abs(chinY - foreY)
        if (faceW < 1f || faceH < 1f) return null

        val yaw = (noseX - (cheekAx + cheekBx) / 2f) / faceW
        val pitch = (noseY - (foreY + chinY) / 2f) / faceH
        val faceSize = faceW / fw

        val noseNx = lm[NOSE].x()
        val noseNy = lm[NOSE].y()
        val inFrame = noseNx in 0.03f..0.97f && noseNy in 0.03f..0.97f

        val reason = when {
            !inFrame -> "Face too close to the frame edge"
            faceSize < MIN_FACE_SIZE -> "Move closer to the camera"
            minOpen < MIN_OPENNESS * 0.8f || openness < MIN_OPENNESS -> "Eyes closed / blinking"
            abs(yaw) > MAX_ABS_YAW -> "Head turned too far"
            else -> null
        }

        return GazeFeatures(u, v, r, yaw, pitch, openness, faceSize, noseNx, noseNy, reason == null, reason)
    }

    private fun eye(
        lm: List<NormalizedLandmark>, fw: Float, fh: Float,
        cornerL: Int, cornerR: Int, up: Int, lo: Int, iris: Int
    ): FloatArray? {
        val lx = lm[cornerL].x() * fw
        val ly = lm[cornerL].y() * fh
        val rx = lm[cornerR].x() * fw
        val ry = lm[cornerR].y() * fh
        val dx = rx - lx
        val dy = ry - ly
        val width = hypot(dx, dy)
        if (width < 6f) return null

        val ax = dx / width
        val ay = dy / width
        val px = -ay
        val py = ax
        val cx = (lx + rx) / 2f
        val cy = (ly + ry) / 2f

        val ix = lm[iris].x() * fw - cx
        val iy = lm[iris].y() * fh - cy
        val u = (ix * ax + iy * ay) / width
        val vPix = ix * px + iy * py
        val v = vPix / width

        val upProj = (lm[up].x() * fw - cx) * px + (lm[up].y() * fh - cy) * py
        val loProj = (lm[lo].x() * fw - cx) * px + (lm[lo].y() * fh - cy) * py
        val opening = loProj - upProj
        if (opening <= 1e-3f) return null

        val r = (vPix - upProj) / opening
        return floatArrayOf(u, v, r, opening / width)
    }
}
