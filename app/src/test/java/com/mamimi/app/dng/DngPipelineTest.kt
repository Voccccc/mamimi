package com.mamimi.app.dng

import com.mamimi.app.isp.IspSettings
import com.mamimi.app.isp.R1ColorMode
import com.mamimi.app.isp.RenderResult
import com.mamimi.app.isp.WbPreset
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class DngPipelineTest {

    @Test
    fun fullBandsMatchSingleFrameAcrossSeamsAndAllOrientations() {
        for (sensor in com.mamimi.app.isp.CcdSensor.entries) compareBands(sensor)
    }

    @Test fun inverseMatrixMapsNeutralToWhiteOnce() {
        val meta = galaxyImage.metadata.copy(
            cameraCalibration1 = null, cameraCalibration2 = null, analogBalance = null,
            forwardMatrix1 = null, forwardMatrix2 = null,
            colorMatrix1 = floatArrayOf(.6f,0f,0f,0f,1f,0f,0f,0f,.4f),
            colorMatrix2 = null, asShotNeutral = floatArrayOf(.57f,1f,.436f))
        val m = DngPipeline.colourMatrix(meta)
        for (row in 0..2) assertEquals(1f, m.sliceArray(row*3..row*3+2).sum(), .001f)
    }

    @Test fun dualIlluminantBlendsInReciprocalTemperature() {
        val identity = floatArrayOf(1f,0f,0f,0f,1f,0f,0f,0f,1f)
        val meta = galaxyImage.metadata.copy(
            cameraCalibration1 = null, cameraCalibration2 = null, analogBalance = null,
            colorMatrix1 = identity, colorMatrix2 = identity,
            calibrationIlluminant1 = 17, calibrationIlluminant2 = 21,
            asShotNeutral = floatArrayOf(.9642f,1f,.8251f))
        val weight = DngColour.weight(meta,DngPipeline.wbGains(meta))
        assertEquals(.765f,weight,.02f)
        val flipped = meta.copy(calibrationIlluminant1 = 21, calibrationIlluminant2 = 17)
        assertEquals(1f-weight,DngColour.weight(flipped,DngPipeline.wbGains(flipped)),.001f)
    }

    private fun compareBands(sensor: com.mamimi.app.isp.CcdSensor) {
        val w = 32
        val h = 266
        val settings = IspSettings(colorMode = R1ColorMode.VIVID, sharpness = 1, contrast = 2, sensor = sensor, mosaic = true, lens = com.mamimi.app.isp.Lens.COMPACT)
        val raw = java.io.File.createTempFile("band-test", ".raw")
        try {
            for (source in listOf(galaxyImage, gx10Image)) {
                val channels = source.metadata.samplesPerPixel
                val size = w * h * channels * 2
                val bytes = ByteArray(size) { (it * 37 + it / 59).toByte() }
                val meta = source.metadata.copy(
                    width = w, height = h, iso = 1600,
                    bitsPerSample = IntArray(channels) { 16 },
                    blackLevel = intArrayOf(0), whiteLevel = intArrayOf(65535),
                    blackLevelRaw = intArrayOf(0), whiteLevelRaw = intArrayOf(65535),
                    littleEndian = true, compression = 1, rowsPerStrip = h,
                    stripOffsets = intArrayOf(0), stripByteCounts = intArrayOf(size)
                )
                val file = DngFile(meta, bytes)
                val image = raw.outputStream().use { DngDecoder.decode(file, full = it) }
                assertArrayEquals(bytes, raw.readBytes())
                val preview = DngDecoder.decode(file, maxLongEdge = 60)
                val gain = DngPipeline.render(preview, settings).exposureGain
                for (o in 1..8) {
                    val oriented = meta.copy(orientation = o)
                    val reference = DngPipeline.render(
                        DngLinearImage(w, h, image.rgb, oriented, 0, gain, 0.23f), settings
                    )
                    val actual = IntArray(w * h)
                    FullDngExport.renderBands(raw, oriented, settings, gain, gradation = 0.23f) { pixels, x, y, bw, bh ->
                        for (row in 0 until bh) {
                            pixels.copyInto(actual, (y + row) * reference.width + x, row * bw, (row + 1) * bw)
                        }
                    }
                    assertArrayEquals("channels=$channels orientation=$o", reference.pixels, actual)
                }
            }
        } finally {
            raw.delete()
        }
    }

    @Test
    fun mirroredOrientationsPreserveEveryPixel() {
        val src = intArrayOf(1, 2, 3, 4, 5, 6)
        for ((orientation, expected) in mapOf(
            2 to intArrayOf(3, 2, 1, 6, 5, 4),
            4 to intArrayOf(4, 5, 6, 1, 2, 3),
            5 to intArrayOf(1, 4, 2, 5, 3, 6),
            7 to intArrayOf(6, 3, 5, 2, 4, 1)
        )) {
            val result = OrientationTransform.apply(src, 3, 2, orientation)
            assertEquals(if (orientation >= 5) 2 else 3, result.width)
            assertArrayEquals(expected, result.pixels)
        }
    }

    companion object {
        private fun resourceBytes(name: String): ByteArray {
            val loader = DngPipelineTest::class.java.classLoader ?: ClassLoader.getSystemClassLoader()
            val stream = loader.getResourceAsStream(name)
                ?: error("$name missing from test resources")
            return stream.use { it.readBytes() }
        }

        private val galaxyImage: DngLinearImage by lazy {
            DngDecoder.decode(DngParser.parse(resourceBytes("sample_galaxy.dng")), maxLongEdge = 2048)
        }
        private val gx10Image: DngLinearImage by lazy {
            DngDecoder.decode(DngParser.parse(resourceBytes("sample_gx10.dng")), maxLongEdge = 2048)
        }
        private val galaxyDefault: RenderResult by lazy {
            DngPipeline.render(galaxyImage, IspSettings())
        }
        private val gx10Default: RenderResult by lazy {
            DngPipeline.render(gx10Image, IspSettings())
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
    }

    private fun assertPixelsOpaqueNonUniform(result: RenderResult) {
        var badAlpha = 0
        var min = Int.MAX_VALUE
        var max = Int.MIN_VALUE
        for (p in result.pixels) {
            if (((p ushr 24) and 0xFF) != 0xFF) badAlpha++
            val luma = lumaOf(p).toInt()
            if (luma < min) min = luma
            if (luma > max) max = luma
        }
        assertEquals(0, badAlpha)
        assertTrue("image appears uniform (min=$min max=$max)", max - min > 20)
    }

    @Test
    fun galaxyDecodeProducesHalfResCacheAndBalancedDefaultRender() {
        val image = galaxyImage
        assertEquals(1824, image.width)
        assertEquals(1368, image.height)
        assertEquals(1824 * 1368 * 3, image.rgb.size)
        assertTrue(image.decodeTimeMs >= 0L)
        assertEquals(3648, image.metadata.width)
        assertEquals(2736, image.metadata.height)
        assertTrue(image.metadata.isLinearRaw)

        // Cached proxy pixel (5,5) samples full-res (10,10), verified rawpy camera RGB [260,615,202].
        val off = image.offset(5, 5)
        assertEquals(260f / 4095f, image.rgb[off], 1e-4f)
        assertEquals(615f / 4095f, image.rgb[off + 1], 1e-4f)
        assertEquals(202f / 4095f, image.rgb[off + 2], 1e-4f)

        val result = galaxyDefault
        assertEquals(1824, result.width)
        assertEquals(1368, result.height)
        assertEquals(1824 * 1368, result.pixels.size)
        assertTrue(result.renderTimeMs >= 0L)
        assertPixelsOpaqueNonUniform(result)
        assertTrue("meanLuma ${result.meanLuma} should be in 0.25..0.45", result.meanLuma in 0.25f..0.45f)

        var recomputedLuma = 0.0
        for (p in result.pixels) {
            val r = (p ushr 16) and 0xFF
            val g = (p ushr 8) and 0xFF
            val b = p and 0xFF
            recomputedLuma += (0.2126 * r + 0.7152 * g + 0.0722 * b) / 255.0
        }
        assertEquals(result.meanLuma, (recomputedLuma / result.pixels.size).toFloat(), 0.002f)
    }

    @Test
    fun vividHasHigherMeanChromaThanStandard() {
        val vivid = DngPipeline.render(galaxyImage, IspSettings(colorMode = R1ColorMode.VIVID))
        val stdChroma = meanChroma(galaxyDefault)
        val vividChroma = meanChroma(vivid)
        assertTrue(
            "Vivid mean chroma $vividChroma should exceed Standard $stdChroma × 1.05",
            vividChroma > stdChroma * 1.05
        )
        assertFalse(galaxyDefault.pixels.contentEquals(vivid.pixels))
    }

    @Test
    fun sharpnessPlusHasMoreEdgeEnergyThanMinus() {
        val plus = DngPipeline.render(galaxyImage, IspSettings(sharpness = 1))
        val minus = DngPipeline.render(galaxyImage, IspSettings(sharpness = -1))
        assertFalse(plus.pixels.contentEquals(minus.pixels))
        val plusEnergy = horizontalEdgeEnergy(plus)
        val minusEnergy = horizontalEdgeEnergy(minus)
        assertTrue(
            "Sharpness + edge energy $plusEnergy should exceed Sharpness − $minusEnergy",
            plusEnergy > minusEnergy
        )
    }

    @Test
    fun contrastSaturationAndSettingsAreDeterministicAndWbIsIgnored() {
        val softContrast = DngPipeline.render(galaxyImage, IspSettings(contrast = -1))
        val hardContrast = DngPipeline.render(galaxyImage, IspSettings(contrast = 1))
        assertFalse(softContrast.pixels.contentEquals(hardContrast.pixels))
        assertFalse(softContrast.pixels.contentEquals(galaxyDefault.pixels))

        val lowSat = DngPipeline.render(galaxyImage, IspSettings(saturation = -1))
        val highSat = DngPipeline.render(galaxyImage, IspSettings(saturation = 1))
        assertFalse(lowSat.pixels.contentEquals(highSat.pixels))
        assertTrue(meanChroma(highSat) > meanChroma(lowSat))

        // WB presets must not affect DNG output (AsShotNeutral only).
        val tungsten = DngPipeline.render(galaxyImage, IspSettings(wb = WbPreset.TUNGSTEN))
        assertTrue(galaxyDefault.pixels.contentEquals(tungsten.pixels))
        assertEquals(galaxyDefault.meanLuma, tungsten.meanLuma, 0.0f)

        // Deterministic: same input and settings produce identical pixels.
        val again = DngPipeline.render(galaxyImage, IspSettings())
        assertTrue(galaxyDefault.pixels.contentEquals(again.pixels))
        assertEquals(galaxyDefault.meanLuma, again.meanLuma, 0.0f)
    }

    @Test
    fun gx10CfaDecodeAndDefaultRenderWork() {
        val image = gx10Image
        assertEquals(1968, image.width)
        assertEquals(1312, image.height)
        assertEquals(1968 * 1312 * 3, image.rgb.size)
        assertEquals(3936, image.metadata.width)
        assertEquals(2624, image.metadata.height)
        assertEquals("RGGB", image.metadata.cfaPattern)

        // Block (0,0) RGGB: R=953@(0,0), G=avg(1487,1483)=1485, B=1628@(1,1).
        val off = image.offset(0, 0)
        assertEquals(953f / 4095f, image.rgb[off], 1e-4f)
        assertEquals(1485f / 4095f, image.rgb[off + 1], 1e-4f)
        assertEquals(1628f / 4095f, image.rgb[off + 2], 1e-4f)
        // Block (5,5) starts at full-res (10,10): verified R site value 826.
        assertEquals(826f / 4095f, image.r(5, 5), 1e-4f)

        val result = gx10Default
        assertEquals(1968, result.width)
        assertEquals(1312, result.height)
        assertEquals(1968 * 1312, result.pixels.size)
        assertPixelsOpaqueNonUniform(result)
        assertTrue("GX10 meanLuma ${result.meanLuma} should be in 0.15..0.50", result.meanLuma in 0.15f..0.50f)
    }

    @Test
    fun orientationHelperSwapsDimensionsFor6And8AndRotatesPixels() {
        assertEquals(4 to 2, OrientationTransform.dimensions(4, 2, 1))
        assertEquals(4 to 2, OrientationTransform.dimensions(4, 2, 3))
        assertEquals(2 to 4, OrientationTransform.dimensions(4, 2, 6))
        assertEquals(2 to 4, OrientationTransform.dimensions(4, 2, 8))

        val src = intArrayOf(1, 2, 3, 4, 5, 6) // 3×2
        val r6 = OrientationTransform.apply(src, 3, 2, 6)
        assertEquals(2, r6.width)
        assertEquals(3, r6.height)
        assertArrayEquals(intArrayOf(4, 1, 5, 2, 6, 3), r6.pixels)

        val r8 = OrientationTransform.apply(src, 3, 2, 8)
        assertEquals(2, r8.width)
        assertEquals(3, r8.height)
        assertArrayEquals(intArrayOf(3, 6, 2, 5, 1, 4), r8.pixels)

        val r3 = OrientationTransform.apply(src, 3, 2, 3)
        assertEquals(3, r3.width)
        assertEquals(2, r3.height)
        assertArrayEquals(intArrayOf(6, 5, 4, 3, 2, 1), r3.pixels)
    }
}
