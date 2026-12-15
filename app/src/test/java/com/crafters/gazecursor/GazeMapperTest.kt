package com.crafters.gazecursor

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class GazeMapperTest {

    private fun truth(u: Float, v: Float, yaw: Float, pitch: Float): FloatArray {
        val x = 0.5f - 3.2f * u + 1.5f * u * u + 0.3f * yaw
        val y = 0.5f + 2.6f * v + 0.7f * u * v - 0.4f * pitch
        return floatArrayOf(x, y)
    }

    private fun samples(rng: Random, noise: Float): List<CalSample> {
        val out = ArrayList<CalSample>()
        var idx = 0
        for (gy in listOf(-0.1f, 0f, 0.1f)) for (gx in listOf(-0.12f, 0f, 0.12f)) {
            val t = truth(gx, gy, 0f, 0f)
            repeat(20) {
                val u = gx + rng.nextGaussian().toFloat() * noise
                val v = gy + rng.nextGaussian().toFloat() * noise
                val yaw = rng.nextGaussian().toFloat() * 0.01f
                val pitch = rng.nextGaussian().toFloat() * 0.01f
                val tt = truth(gx, gy, yaw, pitch)
                out.add(CalSample(floatArrayOf(u, v, 0.5f + v, yaw, pitch), tt[0], tt[1], idx))
            }
            idx++
        }
        return out
    }

    @Test
    fun fitRecoversMappingAtUnseenPoints() {
        val rng = Random(7)
        val mapper = GazeMapper.fit(samples(rng, 0.002f))
        assertNotNull(mapper)
        var worst = 0f
        for (gx in listOf(-0.09f, -0.04f, 0.03f, 0.08f)) for (gy in listOf(-0.07f, 0.02f, 0.06f)) {
            val p = mapper!!.predict(floatArrayOf(gx, gy, 0.5f + gy, 0f, 0f))
            val t = truth(gx, gy, 0f, 0f)
            worst = maxOf(worst, Math.abs(p[0] - t[0]), Math.abs(p[1] - t[1]))
        }
        assertTrue("worst normalised error $worst", worst < 0.05f)
    }

    @Test
    fun tooFewSamplesReturnsNull() {
        assertTrue(GazeMapper.fit(emptyList()) == null)
    }

    @Test
    fun crossValidationIsFinite() {
        val rng = Random(3)
        val cv = GazeMapper.crossValidate(samples(rng, 0.002f), 1080f, 2400f)
        assertNotNull(cv)
        assertTrue(cv!! >= 0f)
    }
}
