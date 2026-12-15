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
        val TARGETS = arrayOf(
            floatArrayOf(0.12f, 0.15f), floatArrayOf(0.50f, 0.15f), floatArrayOf(0.88f, 0.15f),
            floatArrayOf(0.12f, 0.50f), floatArrayOf(0.50f, 0.50f), floatArrayOf(0.88f, 0.50f),
            floatArrayOf(0.12f, 0.85f), floatArrayOf(0.50f, 0.85f), floatArrayOf(0.88f, 0.85f)
        )
        private const val SETTLE_MS = 1500L
        private const val SAMPLES_PER_POINT = 30
        private const val MIN_SAMPLES = 15
        private const val COLLECT_TIMEOUT_MS = 9000L
        private const val MAX_RETRIES = 3
        private const val WINDOW = 8
        private const val STABLE_UV = 0.02f
        private const val STABLE_HEAD = 0.02f
        private const val PREF_KEY = "gaze_mapper_v1"
    }

    private enum class Phase { IDLE, SETTLING, COLLECTING }

    var listener: Listener? = null
    var mapper: GazeMapper? = null
        private set
    var lastErrorPx: Float? = null
        private set

    var headRef: FloatArray? = null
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
    private var pointIdx = 0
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
                val hint = if (!faceFound) "Face not detected" else null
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
        ((pointIdx * SAMPLES_PER_POINT + collected) / (TARGETS.size * SAMPLES_PER_POINT).toFloat())
            .coerceIn(0f, 1f)

    private fun beginSettling(nowMs: Long) {
        phase = Phase.SETTLING
        phaseStartMs = nowMs
        window.clear()
        pointSamples.clear()
        val t = TARGETS[pointIdx]
        listener?.onTarget(pointIdx, TARGETS.size, t[0], t[1])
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
        val t = TARGETS[pointIdx]
        val kept = rejectOutliers(pointSamples)
        for (s in kept) {
            allSamples.add(CalSample(s.toVector(), t[0], t[1], pointIdx))
            refSize += s.faceSize
            refX += s.noseX
            refY += s.noseY
            refN++
        }
        pointIdx++
        retries = 0
        if (pointIdx >= TARGETS.size) finish() else beginSettling(nowMs)
    }

    private fun finish() {
        val samples = ArrayList(allSamples)
        val ref = if (refN > 0) floatArrayOf(refSize / refN, refX / refN, refY / refN) else null
        cancel()
        val m = GazeMapper.fit(samples)
        if (m == null) {
            listener?.onFinished(false, "Calibration failed: not enough usable data. Please retry.")
            return
        }
        val cv = GazeMapper.crossValidate(samples, viewW, viewH)
        val train = GazeMapper.trainingError(m, samples, viewW, viewH)
        mapper = m
        headRef = ref
        lastErrorPx = cv ?: train
        save(m, lastErrorPx, ref)
        val msg = "Calibrated. Fit error ≈ ${train.toInt()} px on the targets" +
            (if (cv != null) ", ≈ ${cv.toInt()} px leave-one-point-out (pessimistic)." else ".") +
            " Real-world accuracy depends on lighting and keeping your head steady."
        listener?.onFinished(true, msg)
    }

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
        if (ref != null) o.put("ref", JSONArray(ref.map { it.toDouble() }))
        prefs.edit().putString(PREF_KEY, o.toString()).apply()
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
                lastErrorPx = if (o.has("err")) o.getDouble("err").toFloat() else null
            }
        } catch (_: Exception) {
            prefs.edit().remove(PREF_KEY).apply()
        }
    }
}
