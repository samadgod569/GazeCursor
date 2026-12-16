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
        // Never let a bad extrapolation throw the cursor far off screen.
        return floatArrayOf(x.toFloat().coerceIn(-0.25f, 1.25f), y.toFloat().coerceIn(-0.25f, 1.25f))
    }

    /** Result of [fitRobust]. Errors are in pixels (leave-one-target-out). */
    class FitResult(
        val mapper: GazeMapper,
        val model: String,
        val cvErrPx: Float,
        val trainErrPx: Float,
        val targetErrPx: Map<Int, Float>,
        val badTargets: List<Int>
    )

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

        // phi order: 0:1  1:u  2:v  3:r  4:u*v  5:u^2  6:v^2  7:yaw  8:pitch
        private val MASK_LINEAR = intArrayOf(0, 1, 2, 7, 8)
        private val MASK_MID = intArrayOf(0, 1, 2, 4, 5, 6, 7, 8)
        private val MASK_FULL = IntArray(N_PHI) { it }
        private val MODELS = listOf("linear" to MASK_LINEAR, "curved" to MASK_MID, "full" to MASK_FULL)
        private val LAMBDAS = doubleArrayOf(0.02, 0.1, 0.4)

        /**
         * Weighted ridge fit. [active] lists which phi terms the model may use (others get weight 0),
         * [weights] gives one weight per sample (null = all 1).
         */
        fun fit(
            samples: List<CalSample>,
            lambda: Double = 0.05,
            active: IntArray = MASK_FULL,
            weights: DoubleArray? = null
        ): GazeMapper? {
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

            val k = active.size
            val ata = Array(k) { DoubleArray(k) }
            val atx = DoubleArray(k)
            val aty = DoubleArray(k)
            var wSum = 0.0
            for ((si, s) in samples.withIndex()) {
                val w = weights?.get(si) ?: 1.0
                if (w <= 0.0) continue
                wSum += w
                val full = phi(standardize(s.features, mean, std))
                for (i in 0 until k) {
                    val pi = full[active[i]]
                    atx[i] += w * pi * s.tx
                    aty[i] += w * pi * s.ty
                    for (j in 0 until k) ata[i][j] += w * pi * full[active[j]]
                }
            }
            if (wSum <= 0.0) return null

            // Ridge on everything except the intercept (active[0] must be 0).
            for (i in 1 until k) ata[i][i] += lambda * wSum

            val rx = solve(ata, atx) ?: return null
            val ry = solve(ata, aty) ?: return null
            val wx = DoubleArray(N_PHI)
            val wy = DoubleArray(N_PHI)
            for (i in 0 until k) { wx[active[i]] = rx[i]; wy[active[i]] = ry[i] }
            return GazeMapper(mean, std, wx, wy)
        }

        private fun targetErrors(
            samples: List<CalSample>, lambda: Double, active: IntArray, w: DoubleArray?, sw: Float, sh: Float
        ): Map<Int, Float> {
            val ids = samples.map { it.targetIndex }.distinct()
            val out = HashMap<Int, Float>()
            for (t in ids) {
                val tr = ArrayList<CalSample>()
                val trW = ArrayList<Double>()
                val te = ArrayList<CalSample>()
                for ((i, s) in samples.withIndex()) {
                    if (s.targetIndex == t) te.add(s) else { tr.add(s); trW.add(w?.get(i) ?: 1.0) }
                }
                val m = fit(tr, lambda, active, trW.toDoubleArray()) ?: continue
                var sum = 0.0
                for (s in te) {
                    val p = m.predict(s.features)
                    sum += sqrt(((p[0] - s.tx) * sw).let { it * it } + ((p[1] - s.ty) * sh).let { it * it })
                }
                out[t] = (sum / te.size).toFloat()
            }
            return out
        }

        private fun medianOf(v: List<Float>): Float {
            val s = v.sorted()
            return if (s.isEmpty()) 0f else s[s.size / 2]
        }

        /**
         * Calibration that tolerates a bad calibration:
         *  1. tries linear / curved / full models and several ridge strengths, picking the one that
         *     predicts held-out targets best (worst target ignored, so one bad point can't steer it);
         *  2. down-weights targets the rest of the data disagrees with (Huber-style);
         *  3. reports which targets look like the user was not really looking at the dot.
         */
        fun fitRobust(samples: List<CalSample>, screenW: Float, screenH: Float): FitResult? {
            val ids = samples.map { it.targetIndex }.distinct()
            if (ids.size < 5) {
                val m = fit(samples) ?: return null
                return FitResult(m, "full", 0f, trainingError(m, samples, screenW, screenH), emptyMap(), emptyList())
            }
            var bestScore = Float.MAX_VALUE
            var bestName = "full"
            var bestActive = MASK_FULL
            var bestLambda = 0.05
            var bestErrs: Map<Int, Float> = emptyMap()
            for ((name, active) in MODELS) for (lam in LAMBDAS) {
                val errs = targetErrors(samples, lam, active, null, screenW, screenH)
                if (errs.size < 5) continue
                val sorted = errs.values.sorted()
                val kept = sorted.dropLast(1) // ignore the single worst target
                val score = kept.sum() / kept.size
                if (score < bestScore) {
                    bestScore = score; bestName = name; bestActive = active
                    bestLambda = lam; bestErrs = errs
                }
            }
            if (bestErrs.isEmpty()) {
                val m = fit(samples) ?: return null
                return FitResult(m, "full", 0f, trainingError(m, samples, screenW, screenH), emptyMap(), emptyList())
            }

            val sorted = bestErrs.values.sorted()
            val med = medianOf(sorted.take(maxOf(1, (sorted.size + 1) / 2)))
            val scale = maxOf(med, 0.08f * screenW)
            val tw = HashMap<Int, Double>()
            for ((t, e) in bestErrs) {
                tw[t] = if (e <= 2f * scale) 1.0 else maxOf((2f * scale / e).toDouble().let { it * it }, 0.05)
            }
            val weights = DoubleArray(samples.size) { tw[samples[it].targetIndex] ?: 1.0 }
            val m = fit(samples, bestLambda, bestActive, weights) ?: return null

            val badLimit = maxOf(2.5f * med, 0.15f * screenW)
            val bad = bestErrs.entries.filter { it.value > badLimit }
                .sortedByDescending { it.value }.take(2).map { it.key }

            val cv = bestErrs.values.sum() / bestErrs.size
            return FitResult(
                m, bestName, cv, trainingError(m, samples, screenW, screenH), bestErrs, bad
            )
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
