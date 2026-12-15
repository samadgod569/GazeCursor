package com.crafters.gazecursor

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

class GazeFeatures(

    val u: Float,

    val v: Float,

    val r: Float,

    val yaw: Float,

    val pitch: Float,

    val openness: Float,

    val faceSize: Float,
    val noseX: Float,
    val noseY: Float,

    val usable: Boolean,

    val reason: String?
) {
    fun toVector() = floatArrayOf(u, v, r, yaw, pitch)
}

class CalSample(val features: FloatArray, val tx: Float, val ty: Float, val targetIndex: Int)

class GazeMapper(
    val mean: DoubleArray,
    val std: DoubleArray,
    val wx: DoubleArray,
    val wy: DoubleArray
) {

    fun predict(f: GazeFeatures): FloatArray = predict(f.toVector())

    fun predict(raw: FloatArray): FloatArray {
        val p = phi(standardize(raw, mean, std))
        var x = 0.0
        var y = 0.0
        for (i in p.indices) {
            x += p[i] * wx[i]
            y += p[i] * wy[i]
        }
        return floatArrayOf(x.toFloat(), y.toFloat())
    }

    companion object {
        const val N_IN = 5
        const val N_PHI = 9
        private val STD_FLOOR = doubleArrayOf(0.01, 0.01, 0.03, 0.02, 0.02)
        private const val Z_LIMIT = 5.0

        private fun standardize(raw: FloatArray, mean: DoubleArray, std: DoubleArray): DoubleArray {
            val z = DoubleArray(N_IN)
            for (k in 0 until N_IN) {
                z[k] = ((raw[k] - mean[k]) / std[k]).coerceIn(-Z_LIMIT, Z_LIMIT)
            }
            return z
        }

        private fun phi(z: DoubleArray) = doubleArrayOf(
            1.0, z[0], z[1], z[2], z[0] * z[1], z[0] * z[0], z[1] * z[1], z[3], z[4]
        )

        fun fit(samples: List<CalSample>, lambda: Double = 0.05): GazeMapper? {
            val n = samples.size
            if (n < N_PHI * 2) return null

            val mean = DoubleArray(N_IN)
            for (s in samples) for (k in 0 until N_IN) mean[k] += s.features[k].toDouble()
            for (k in 0 until N_IN) mean[k] /= n

            val std = DoubleArray(N_IN)
            for (s in samples) for (k in 0 until N_IN) {
                val d = s.features[k] - mean[k]
                std[k] += d * d
            }
            for (k in 0 until N_IN) std[k] = max(sqrt(std[k] / n), STD_FLOOR[k])

            val ata = Array(N_PHI) { DoubleArray(N_PHI) }
            val atx = DoubleArray(N_PHI)
            val aty = DoubleArray(N_PHI)
            for (s in samples) {
                val p = phi(standardize(s.features, mean, std))
                for (i in 0 until N_PHI) {
                    atx[i] += p[i] * s.tx
                    aty[i] += p[i] * s.ty
                    for (j in 0 until N_PHI) ata[i][j] += p[i] * p[j]
                }
            }

            for (i in 1 until N_PHI) ata[i][i] += lambda * n

            val wx = solve(ata, atx) ?: return null
            val wy = solve(ata, aty) ?: return null
            return GazeMapper(mean, std, wx, wy)
        }

        fun crossValidate(samples: List<CalSample>, screenW: Float, screenH: Float): Float? {
            val targets = samples.map { it.targetIndex }.distinct()
            if (targets.size < 5) return null
            var sum = 0.0
            var count = 0
            for (t in targets) {
                val train = samples.filter { it.targetIndex != t }
                val test = samples.filter { it.targetIndex == t }
                val m = fit(train) ?: continue
                for (s in test) {
                    val p = m.predict(s.features)
                    val dx = (p[0] - s.tx) * screenW
                    val dy = (p[1] - s.ty) * screenH
                    sum += sqrt((dx * dx + dy * dy).toDouble())
                    count++
                }
            }
            return if (count == 0) null else (sum / count).toFloat()
        }

        fun trainingError(m: GazeMapper, samples: List<CalSample>, screenW: Float, screenH: Float): Float {
            if (samples.isEmpty()) return 0f
            var sum = 0.0
            for (s in samples) {
                val p = m.predict(s.features)
                val dx = (p[0] - s.tx) * screenW
                val dy = (p[1] - s.ty) * screenH
                sum += sqrt((dx * dx + dy * dy).toDouble())
            }
            return (sum / samples.size).toFloat()
        }

        private fun solve(a: Array<DoubleArray>, b: DoubleArray): DoubleArray? {
            val n = b.size
            val m = Array(n) { i -> a[i].copyOf() }
            val x = b.copyOf()
            for (col in 0 until n) {
                var piv = col
                for (r in col + 1 until n) if (abs(m[r][col]) > abs(m[piv][col])) piv = r
                if (abs(m[piv][col]) < 1e-12) return null
                if (piv != col) {
                    val tmp = m[piv]; m[piv] = m[col]; m[col] = tmp
                    val tb = x[piv]; x[piv] = x[col]; x[col] = tb
                }
                for (r in col + 1 until n) {
                    val f = m[r][col] / m[col][col]
                    if (f == 0.0) continue
                    for (c in col until n) m[r][c] -= f * m[col][c]
                    x[r] -= f * x[col]
                }
            }
            for (r in n - 1 downTo 0) {
                var s = x[r]
                for (c in r + 1 until n) s -= m[r][c] * x[c]
                x[r] = s / m[r][r]
            }
            return x
        }
    }
}

class OneEuroFilter(
    private val minCutoff: Double,
    private val beta: Double,
    private val dCutoff: Double = 1.0
) {
    private var xPrev = 0.0
    private var dxPrev = 0.0
    private var tPrev = 0.0
    private var initialised = false

    fun reset() {
        initialised = false
    }

    private fun alpha(cutoff: Double, dt: Double): Double {
        val tau = 1.0 / (2.0 * Math.PI * cutoff)
        return 1.0 / (1.0 + tau / dt)
    }

    fun filter(x: Double, tSeconds: Double): Double {
        if (!initialised) {
            initialised = true
            xPrev = x
            dxPrev = 0.0
            tPrev = tSeconds
            return x
        }
        val dt = max(tSeconds - tPrev, 1e-3)
        val dx = (x - xPrev) / dt
        val aD = alpha(dCutoff, dt)
        val dxHat = aD * dx + (1 - aD) * dxPrev
        val cutoff = minCutoff + beta * abs(dxHat)
        val a = alpha(cutoff, dt)
        val xHat = a * x + (1 - a) * xPrev
        xPrev = xHat
        dxPrev = dxHat
        tPrev = tSeconds
        return xHat
    }
}

class FeatureSmoother(private val size: Int = 5) {
    private val buf = ArrayDeque<FloatArray>()

    fun reset() = buf.clear()

    fun push(v: FloatArray): FloatArray {
        buf.addLast(v)
        if (buf.size > size) buf.removeFirst()
        val out = FloatArray(v.size)
        val tmp = FloatArray(buf.size)
        for (k in v.indices) {
            for ((i, b) in buf.withIndex()) tmp[i] = b[k]
            tmp.sort()
            out[k] = tmp[tmp.size / 2]
        }
        return out
    }
}
