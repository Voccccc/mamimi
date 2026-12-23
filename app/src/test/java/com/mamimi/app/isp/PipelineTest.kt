package com.mamimi.app.isp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class PipelineTest {
    @Test fun ccdBeforeRealModeIsRepeatableAndDoesNotChangeTheSource() {
        val settings = IspSettings(sensor = CcdSensor.F828, colorMode = R1ColorMode.REAL)
        val first = R1Pipeline.render(raw, settings)
        assertFalse(first.pixels.contentEquals(R1Pipeline.render(raw, settings.copy(sensor = CcdSensor.OFF)).pixels))
        assertTrue(first.pixels.contentEquals(R1Pipeline.render(raw, settings).pixels))
    }

    companion object {
        private val raw: R1RawFile by lazy {
            val loader = PipelineTest::class.java.classLoader ?: ClassLoader.getSystemClassLoader()
            val stream = loader.getResourceAsStream("sample_r1.sr2")
                ?: error("sample_r1.sr2 missing from test resources")
            val bytes = stream.use { it.readBytes() }
            Sr2Parser.parse(bytes)
        }

        private val defaultResult: RenderResult by lazy {
            R1Pipeline.render(raw, IspSettings())
        }

        private fun lumaOf(pixel: Int): Double {
            val r = (pixel ushr 16) and 0xFF
            val g = (pixel ushr 8) and 0xFF
            val b = pixel and 0xFF
            return 0.2126 * r + 0.7152 * g + 0.0722 * b
        }

        private fun meanChroma(result: RenderResult): Double {
            var sum = 0.0
            for (p in result.pixels) {
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF
                sum += (abs(r - g) + abs(g - b)) / 2.0
            }
            return sum / result.pixels.size
        }

        private fun horizontalEdgeEnergy(result: RenderResult): Double {
            var sum = 0.0
            var count = 0L
            for (y in 0 until result.height) {
                val row = y * result.width
                var prev = lumaOf(result.pixels[row])
                for (x in 1 until result.width) {
                    val current = lumaOf(result.pixels[row + x])
                    sum += abs(current - prev)
                    prev = current
                    count++
                }
            }
            return sum / count
        }

        private fun means(result: RenderResult): DoubleArray {
            var sr = 0.0
            var sg = 0.0
            var sb = 0.0
            for (p in result.pixels) {
                sr += (p ushr 16) and 0xFF
                sg += (p ushr 8) and 0xFF
                sb += p and 0xFF
            }
            val n = result.pixels.size.toDouble()
            return doubleArrayOf(sr / n, sg / n, sb / n)
        }
    }

    @Test
    fun cropMappingProducesHalfResolutionProxy() {
        assertEquals(16, R1Pipeline.CROP_X0)
        assertEquals(8, R1Pipeline.CROP_Y0)
        assertEquals(3888, R1Pipeline.CROP_WIDTH)
        assertEquals(2592, R1Pipeline.CROP_HEIGHT)
        assertEquals(1944, R1Pipeline.OUTPUT_WIDTH)
        assertEquals(1296, R1Pipeline.OUTPUT_HEIGHT)
        assertEquals(R1Pipeline.CROP_WIDTH / 2, R1Pipeline.OUTPUT_WIDTH)
        assertEquals(R1Pipeline.CROP_HEIGHT / 2, R1Pipeline.OUTPUT_HEIGHT)
    }

    @Test
    fun defaultRenderIsOpaqueNonUniformAndExposedInExpectedRange() {
        val result = defaultResult
        assertEquals(1944, result.width)
        assertEquals(1296, result.height)
        assertEquals(1944 * 1296, result.pixels.size)
        assertTrue("renderTimeMs should be non-negative", result.renderTimeMs >= 0L)

        var badAlpha = 0
        var sumR = 0.0
        var sumG = 0.0
        var sumB = 0.0
        var sumSqR = 0.0
        var sumSqG = 0.0
        var sumSqB = 0.0
        var recomputedLuma = 0.0
        for (p in result.pixels) {
            if (((p ushr 24) and 0xFF) != 0xFF) badAlpha++
            val r = (p ushr 16) and 0xFF
            val g = (p ushr 8) and 0xFF
            val b = p and 0xFF
            sumR += r
            sumG += g
            sumB += b
            sumSqR += r.toDouble() * r
            sumSqG += g.toDouble() * g
            sumSqB += b.toDouble() * b
            recomputedLuma += (0.2126 * r + 0.7152 * g + 0.0722 * b) / 255.0
        }
        assertEquals(0, badAlpha)

        val n = result.pixels.size.toDouble()
        val varR = sumSqR / n - (sumR / n) * (sumR / n)
        val varG = sumSqG / n - (sumG / n) * (sumG / n)
        val varB = sumSqB / n - (sumB / n) * (sumB / n)
        assertTrue("R channel variance should be > 0, was $varR", varR > 0.0)
        assertTrue("G channel variance should be > 0, was $varG", varG > 0.0)
        assertTrue("B channel variance should be > 0, was $varB", varB > 0.0)

        assertTrue("meanLuma ${result.meanLuma} should be in 0.25..0.45", result.meanLuma in 0.25f..0.45f)
        assertEquals(result.meanLuma, (recomputedLuma / n).toFloat(), 0.002f)
    }

    @Test
    fun vividHasHigherMeanChromaThanStandard() {
        val vivid = R1Pipeline.render(raw, IspSettings(colorMode = R1ColorMode.VIVID))
        val stdChroma = meanChroma(defaultResult)
        val vividChroma = meanChroma(vivid)
        assertTrue(
            "Vivid mean chroma $vividChroma should exceed Standard $stdChroma",
            vividChroma > stdChroma * 1.05
        )
        assertFalse(defaultResult.pixels.contentEquals(vivid.pixels))
    }

    @Test
    fun sharpnessPlusHasMoreEdgeEnergyThanMinus() {
        val plus = R1Pipeline.render(raw, IspSettings(sharpness = 1))
        val minus = R1Pipeline.render(raw, IspSettings(sharpness = -1))
        assertFalse(plus.pixels.contentEquals(minus.pixels))
        val plusEnergy = horizontalEdgeEnergy(plus)
        val minusEnergy = horizontalEdgeEnergy(minus)
        assertTrue(
            "Sharpness + edge energy $plusEnergy should exceed Sharpness - $minusEnergy",
            plusEnergy > minusEnergy * 1.02
        )
    }

    @Test
    fun tungstenWhiteBalanceDiffersFromDaylight() {
        val daylight = R1Pipeline.render(raw, IspSettings(wb = WbPreset.DAYLIGHT))
        val tungsten = R1Pipeline.render(raw, IspSettings(wb = WbPreset.TUNGSTEN))
        assertFalse(daylight.pixels.contentEquals(tungsten.pixels))
        val dayMeans = means(daylight)
        val tungMeans = means(tungsten)
        val meanShift = abs(dayMeans[0] - tungMeans[0]) + abs(dayMeans[2] - tungMeans[2])
        assertTrue("Tungsten should visibly shift mean RGB versus Daylight (shift=$meanShift)", meanShift > 1.0)
    }

    @Test
    fun contrastAndSaturationLevelsChangeOutputDeterministically() {
        val softContrast = R1Pipeline.render(raw, IspSettings(contrast = -1))
        val hardContrast = R1Pipeline.render(raw, IspSettings(contrast = 1))
        assertFalse(softContrast.pixels.contentEquals(hardContrast.pixels))

        val lowSat = R1Pipeline.render(raw, IspSettings(saturation = -1))
        val highSat = R1Pipeline.render(raw, IspSettings(saturation = 1))
        assertFalse(lowSat.pixels.contentEquals(highSat.pixels))
        assertTrue(meanChroma(highSat) > meanChroma(lowSat))

        // Deterministic: same input and settings produce identical pixels.
        val again = R1Pipeline.render(raw, IspSettings())
        assertTrue(defaultResult.pixels.contentEquals(again.pixels))
        assertEquals(defaultResult.meanLuma, again.meanLuma, 0.0f)
    }
}
