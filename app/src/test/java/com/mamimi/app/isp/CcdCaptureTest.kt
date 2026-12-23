package com.mamimi.app.isp

import org.junit.Assert.*
import org.junit.Test

class CcdCaptureTest {
    private fun capture(
        sensor: CcdSensor, noise: CcdNoise, iso: Int = 100, value: Float = .2f, step: Int = 1,
        red: Float = value, seed: Int = 331
    ): Array<FloatArray> {
        val w = 256 / step
        val planes = Array(3) { channel -> FloatArray(w*w) { if (channel == 0) red else value } }
        CcdCapture.apply(planes[0], planes[1], planes[2], w, w,
            IspSettings(sensor = sensor, noise = noise), iso, 1f, seed, step)
        return planes
    }

    @Test fun disabledAndNeutralArePreserved() {
        assertTrue(capture(CcdSensor.OFF, CcdNoise.HIGH)[0].all { it == .2f })
        for (sensor in listOf(CcdSensor.F828, CcdSensor.V3)) {
            val neutral = capture(sensor, CcdNoise.OFF)
            for (channel in neutral) assertTrue(channel.all { kotlin.math.abs(it - .2f) < .0003f })
            val red = capture(sensor, CcdNoise.OFF, red = .9f)
            assertTrue(red[0][0] in .6f.. .89f)
            assertTrue(red[0].all { it == red[0][0] })
        }
        assertNotEquals(capture(CcdSensor.V3, CcdNoise.OFF, red = .9f)[0][0],
            capture(CcdSensor.F828, CcdNoise.OFF, red = .9f)[0][0])
    }

    @Test fun noiseDependsOnSignalSensitivityAndProfile() {
        fun variance(sensor: CcdSensor, signal: Float, iso: Int, noise: CcdNoise = CcdNoise.AUTO): Double {
            val plane = capture(sensor, noise, iso, signal)[0]
            val mean = plane.average()
            return plane.sumOf { (it - mean) * (it - mean) } / plane.size
        }
        for (sensor in listOf(CcdSensor.F828, CcdSensor.V3)) {
            assertTrue(variance(sensor, 0f, 100) > 0)
            assertTrue(variance(sensor, .4f, 100) > variance(sensor, .05f, 100) * 4)
            assertTrue(variance(sensor, .2f, 800) > variance(sensor, .2f, 100) * 5)
            assertTrue(variance(sensor, .2f, 100, CcdNoise.HIGH) >
                variance(sensor, .2f, 100, CcdNoise.LOW))
        }
        assertTrue(variance(CcdSensor.V3, .2f, 100) > variance(CcdSensor.F828, .2f, 100))
    }

    @Test fun proxySamplesSameNoiseFieldAsOriginal() {
        for (sensor in listOf(CcdSensor.F828, CcdSensor.V3)) {
            val full = capture(sensor, CcdNoise.AUTO)
            val small = capture(sensor, CcdNoise.AUTO, step = 4)
            for (c in 0..2) for (y in 0..63) for (x in 0..63)
                assertEquals(full[c][4*y*256+4*x], small[c][y*64+x], 0f)
            assertFalse(full[0].contentEquals(capture(sensor, CcdNoise.AUTO, seed = 332)[0]))
        }
    }
}
