package com.crafters.gazecursor

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sqrt

class CalibrationManager(private val prefs: SharedPreferences) {

    interface Listener {
        fun onTarget(index: Int, total: Int, nx: Float, ny: Float)
        fun onProgress(overall: Float, pointProgress: Float, settling: Boolean, hint: String?)
        fun onFinished(success: Boolean, message: String)
    }

    companion object {
        // 4x4 grid (corners and edges included, where webcam gaze error is largest), snake order
        // so the eyes travel the shortest distance between dots.
        private val GX = floatArrayOf(0.12f, 0.373f, 0.627f, 0.88f)
        private val GY = floatArrayOf(0.15f, 0.383f, 0.617f, 0.85f)
        val TARGETS: Array<FloatArray> = Array(16) { i ->
            val row = i / 4
            val col = if (row % 2 == 0) i % 4 else 3 - i % 4
            floatArrayOf(GX[col], GY[row])
        }
        /**
         * The mapper is trained on the real dot positions, so its output is ALREADY in screen fractions.
         * Any extra gain would push the cursor past the dot you are looking at (an old 1/0.76 "stretch"
         * put the corner dots at the screen edge and the 4 inner dots ~4-12% of the screen off). Keep at 1.
         */
        const val GAIN_X: Float = 1f
        const val GAIN_Y: Float = 1f
        private const val SETTLE_MS = 1500L
        private const val SAMPLES_PER_POINT = 30
        private const val MIN_SAMPLES = 15
        private const val COLLECT_TIMEOUT_MS = 9000L
        private const val MAX_RETRIES = 3
        private const val WINDOW = 8
        private const val STABLE_UV = 0.02f
        private const val STABLE_HEAD = 0.02f
        private const val PREF_KEY = "gaze_mapper_v2"
    }

    private enum class Phase { IDLE, SETTLING, COLLECTING }

    var listener: Listener? = null
    var mapper: GazeMapper? = null
        private set
    var lastErrorPx: Float? = null
        private set

    var headRef: FloatArray? = null
        private set

    /** 0..100 smoothing suggested from this device's measured jitter (null if unknown). */
    var suggestedSmoothing: Int? = null
        private set

    private var refSize = 0f
    private var refX = 0f
    private var refY = 0f
    private var refN = 0

    fun headDeviation(f: GazeFeatures): String? {
        val m = mapper ?: return null
        val ref = headRef ?: return null
        if (abs(f.yaw - m.mean[3].toFloat()) > 0.08f || abs(f.pitch - m.mean[4].toFloat()) > 0.08f)
            return "Head turned since calibration"
        if (ref[0] > 0f && abs(f.faceSize / ref[0] - 1f) > 0.18f) return "Moved closer/farther since calibration"
        if (hypot(f.noseX - ref[1], f.noseY - ref[2]) > 0.12f) return "Head moved since calibration"
        return null
    }

    val isActive: Boolean get() = phase != Phase.IDLE

    private var phase = Phase.IDLE
    private var pointIdx = 0          // position in [queue]
    private val queue = ArrayList<Int>() // target indices to collect, in order
    private var repaired = false
    private var repairedCount = 0
    private var phaseStartMs = 0L
    private var retries = 0
    private var viewW = 1f
    private var viewH = 1f
    private val window = ArrayDeque<GazeFeatures>()
    private val pointSamples = ArrayList<GazeFeatures>()
    private val allSamples = ArrayList<CalSample>()

    init {
        load()
    }

    fun start(viewWidth: Int, viewHeight: Int, nowMs: Long) {
        viewW = max(viewWidth, 1).toFloat()
        viewH = max(viewHeight, 1).toFloat()
        pointIdx = 0
        retries = 0
        repaired = false
        repairedCount = 0
        queue.clear()
        for (i in TARGETS.indices) queue.add(i)
        allSamples.clear()
        refSize = 0f; refX = 0f; refY = 0f; refN = 0
        beginSettling(nowMs)
    }

    fun cancel() {
        phase = Phase.IDLE
        window.clear()
        pointSamples.clear()
        allSamples.clear()
    }

    fun clearSaved() {
        mapper = null
        headRef = null
        lastErrorPx = null
        prefs.edit().remove(PREF_KEY).apply()
    }

    fun onFrame(f: GazeFeatures?, faceFound: Boolean, nowMs: Long) {
        when (phase) {
            Phase.IDLE -> return
            Phase.SETTLING -> {
                val hint = when {
                    !faceFound -> "Face not detected"
                    pointIdx >= TARGETS.size -> "Re-checking a dot that looked off \u2014 look right at its center"
                    else -> null
                }
                listener?.onProgress(overall(0), 0f, true, hint)
                if (nowMs - phaseStartMs >= SETTLE_MS) {
                    phase = Phase.COLLECTING
                    phaseStartMs = nowMs
                    window.clear()
                    pointSamples.clear()
                }
            }
            Phase.COLLECTING -> {
                var hint: String? = null
                if (f == null) {
                    window.clear()
                    hint = if (!faceFound) "Face not detected" else "Keep your eyes open and face the screen"
                } else {
                    window.addLast(f)
                    if (window.size > WINDOW) window.removeFirst()
                    if (window.size == WINDOW) {
                        if (isStable()) pointSamples.add(f) else hint = "Hold your gaze steady on the dot"
                    }
                }
                val got = pointSamples.size
                listener?.onProgress(overall(got), got / SAMPLES_PER_POINT.toFloat(), false, hint)

                if (got >= SAMPLES_PER_POINT) {
                    finishPoint(nowMs)
                } else if (nowMs - phaseStartMs > COLLECT_TIMEOUT_MS) {
                    if (got >= MIN_SAMPLES) finishPoint(nowMs) else retryPoint(nowMs)
                }
            }
        }
    }

    private fun overall(collected: Int): Float =
        ((pointIdx * SAMPLES_PER_POINT + collected) / (queue.size * SAMPLES_PER_POINT).toFloat())
            .coerceIn(0f, 1f)

    private fun beginSettling(nowMs: Long) {
        phase = Phase.SETTLING
        phaseStartMs = nowMs
        window.clear()
        pointSamples.clear()
        val t = TARGETS[queue[pointIdx]]
        listener?.onTarget(pointIdx, queue.size, t[0], t[1])
    }

    private fun retryPoint(nowMs: Long) {
        retries++
        if (retries > MAX_RETRIES) {
            cancel()
            listener?.onFinished(
                false,
                "Calibration failed: could not get steady samples. Improve lighting, keep your " +
                    "face fully in view and try again."
            )
            return
        }
        beginSettling(nowMs)
    }

    private fun finishPoint(nowMs: Long) {
        val ti = queue[pointIdx]
        val t = TARGETS[ti]
        val kept = rejectOutliers(pointSamples)
        for (s in kept) {
            allSamples.add(CalSample(s.toVector(), t[0], t[1], ti))
            refSize += s.faceSize
            refX += s.noseX
            refY += s.noseY
            refN++
        }
        pointIdx++
        retries = 0
        if (pointIdx >= queue.size) finish(nowMs) else beginSettling(nowMs)
    }

    private fun finish(nowMs: Long) {
        val ref = if (refN > 0) floatArrayOf(refSize / refN, refX / refN, refY / refN) else null
        val res = GazeMapper.fitRobust(allSamples, viewW, viewH)
        if (res == null) {
            cancel()
            listener?.onFinished(false, "Calibration failed: not enough usable data. Please retry.")
            return
        }

        // Some dots look like the user was not really looking at them: re-collect just those, once.
        if (!repaired && res.badTargets.isNotEmpty()) {
            repaired = true
            repairedCount = res.badTargets.size
            val bad = res.badTargets
            allSamples.removeAll { it.targetIndex in bad }
            queue.addAll(bad)
            retries = 0
            beginSettling(nowMs)
            return
        }

        val samplesCopy = ArrayList(allSamples)
        cancel()
        mapper = res.mapper
        headRef = ref
        suggestedSmoothing = smoothingFromJitter(jitterPx(res.mapper, samplesCopy))
        lastErrorPx = res.cvErrPx
        save(res.mapper, lastErrorPx, ref)

        val tolerable = 0.18f * minOf(viewW, viewH)
        val quality = when {
            res.cvErrPx <= tolerable * 0.6f -> "Good"
            res.cvErrPx <= tolerable -> "OK"
            else -> "Rough"
        }
        val msg = StringBuilder("Calibrated ($quality). ")
        msg.append("Fit error \u2248 ${res.trainErrPx.toInt()} px on the targets, ")
        msg.append("\u2248 ${res.cvErrPx.toInt()} px on held-out points. ")
        msg.append("Model: ${res.model}. ")
        if (repairedCount > 0) msg.append("Re-checked $repairedCount dot(s) that looked off. ")
        if (res.badTargets.isNotEmpty()) {
            msg.append("Some dots still disagree with the rest and were down-weighted; ")
            msg.append("for best accuracy recalibrate with a steady head and good light.")
        } else if (quality == "Rough") {
            msg.append("Accuracy is limited by lighting or head movement; try again facing a light source.")
        }
        listener?.onFinished(true, msg.toString().trim())
    }

    /** Average on-screen wobble (px) of the raw prediction while the user holds a steady gaze. */
    private fun jitterPx(m: GazeMapper, samples: List<CalSample>): Float {
        var sum = 0f
        var n = 0
        for ((_, list) in samples.groupBy { it.targetIndex }) {
            if (list.size < 5) continue
            val xs = FloatArray(list.size)
            val ys = FloatArray(list.size)
            for ((i, s) in list.withIndex()) {
                val p = m.predict(s.features)
                xs[i] = p[0] * viewW * GAIN_X
                ys[i] = p[1] * viewH * GAIN_Y
            }
            sum += hypot(stdArr(xs), stdArr(ys))
            n++
        }
        return if (n == 0) 25f else sum / n
    }

    private fun stdArr(a: FloatArray): Float {
        var mean = 0f
        for (v in a) mean += v
        mean /= a.size
        var s = 0f
        for (v in a) s += (v - mean) * (v - mean)
        return sqrt(s / a.size)
    }

    private fun smoothingFromJitter(j: Float): Int =
        (20f + 70f * ((j - 8f) / 45f).coerceIn(0f, 1f)).toInt()

    private fun isStable(): Boolean =
        stdOf { it.u } < STABLE_UV && stdOf { it.v } < STABLE_UV &&
            stdOf { it.yaw } < STABLE_HEAD && stdOf { it.pitch } < STABLE_HEAD

    private inline fun stdOf(sel: (GazeFeatures) -> Float): Float {
        var mean = 0f
        for (f in window) mean += sel(f)
        mean /= window.size
        var s = 0f
        for (f in window) {
            val d = sel(f) - mean
            s += d * d
        }
        return sqrt(s / window.size)
    }

    private fun median(v: FloatArray): Float {
        val s = v.sortedArray()
        return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2f
    }

    private fun rejectOutliers(list: List<GazeFeatures>): List<GazeFeatures> {
        if (list.size < 6) return list
        val us = FloatArray(list.size) { list[it].u }
        val vs = FloatArray(list.size) { list[it].v }
        val mu = median(us)
        val mv = median(vs)
        val madU = max(median(FloatArray(us.size) { abs(us[it] - mu) }) * 1.4826f, 0.004f)
        val madV = max(median(FloatArray(vs.size) { abs(vs[it] - mv) }) * 1.4826f, 0.004f)
        val kept = list.filter { abs(it.u - mu) <= 3.5f * madU && abs(it.v - mv) <= 3.5f * madV }
        return if (kept.size >= 6) kept else list
    }

    private fun save(m: GazeMapper, err: Float?, ref: FloatArray?) {
        val o = JSONObject()
        o.put("mean", JSONArray(m.mean.toList()))
        o.put("std", JSONArray(m.std.toList()))
        o.put("wx", JSONArray(m.wx.toList()))
        o.put("wy", JSONArray(m.wy.toList()))
        if (err != null) o.put("err", err.toDouble())
        suggestedSmoothing?.let { o.put("smooth", it) }
        if (ref != null) o.put("ref", JSONArray(ref.map { it.toDouble() }))
        prefs.edit().putString(PREF_KEY, o.toString()).remove("drift_x").remove("drift_y").apply()
    }

    private fun load() {
        val s = prefs.getString(PREF_KEY, null) ?: return
        try {
            val o = JSONObject(s)
            fun arr(k: String): DoubleArray {
                val a = o.getJSONArray(k)
                return DoubleArray(a.length()) { a.getDouble(it) }
            }
            val mean = arr("mean")
            val std = arr("std")
            val wx = arr("wx")
            val wy = arr("wy")
            if (mean.size == GazeMapper.N_IN && std.size == GazeMapper.N_IN &&
                wx.size == GazeMapper.N_PHI && wy.size == GazeMapper.N_PHI
            ) {
                mapper = GazeMapper(mean, std, wx, wy)
                if (o.has("ref")) {
                    val a = o.getJSONArray("ref")
                    if (a.length() == 3) headRef = floatArrayOf(a.getDouble(0).toFloat(), a.getDouble(1).toFloat(), a.getDouble(2).toFloat())
                }
                if (o.has("smooth")) suggestedSmoothing = o.getInt("smooth")
                lastErrorPx = if (o.has("err")) o.getDouble("err").toFloat() else null
            }
        } catch (_: Exception) {
            prefs.edit().remove(PREF_KEY).apply()
        }
    }
}
