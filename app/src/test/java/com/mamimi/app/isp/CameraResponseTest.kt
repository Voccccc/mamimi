package com.mamimi.app.isp

import org.junit.Assert.*
import org.junit.Test
import org.junit.Assume.assumeTrue
import java.io.File
import android.graphics.BitmapFactory
import kotlin.math.abs
import kotlin.math.roundToInt

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34])
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class CameraResponseTest {
    @Test fun f828PreviewChromaNoiseExperiment() {
        val path = System.getProperty("mamimi.f828")
        assumeTrue(!path.isNullOrBlank())
        val bytes = File(path!!).readBytes()
        // CC0 DSC06227.SRF #1351. Use its JPEG preview only as scene content.
        val jpeg = BitmapFactory.decodeByteArray(bytes, 740, bytes.size - 740)
        assertEquals(640, jpeg.width)
        assertEquals(480, jpeg.height)
        val pixels = IntArray(jpeg.width * jpeg.height)
        jpeg.getPixels(pixels, 0, jpeg.width, 0, 0, jpeg.width, jpeg.height)
        val channels = Array(3) { c ->
            FloatArray(pixels.size) { i ->
                val code = ((pixels[i] ushr (16-8*c)) and 255) / 255f
                code * code
            }
        }
        // Stress the simulated readout on real texture. This JPEG already contains optics.
        for (mosaic in listOf(false,true)) {
            val (r,g,b) = channels.map { it.copyOf() }
            val options = IspSettings(sensor = CcdSensor.F828, noise = CcdNoise.OFF, mosaic = mosaic)
            CcdCapture.apply(r,g,b,jpeg.width,jpeg.height,options,100,1f,0)
            val planes = arrayOf(r,g,b)
            val diff = planes.indices.sumOf { c ->
                pixels.indices.sumOf { abs(planes[c][it]-channels[c][it]).toDouble() }
            } / (pixels.size*3)
            println("F828 preview mosaic=$mosaic linear MAE $diff")
            assertTrue(diff > 0 && diff < .08)
        }
        fun develop(noisy: Boolean, iso: Int): IntArray {
            val (r, g, b) = channels.map { it.copyOf() }
            val rng = java.util.Random(828)
            if (noisy) for (i in pixels.indices) {
                val dr = 0.015f * rng.nextGaussian().toFloat()
                val db = 0.015f * rng.nextGaussian().toFloat()
                r[i] += dr
                b[i] += db
                g[i] -= (0.2126f*dr + 0.0722f*db) / 0.7152f
            }
            return CyberShotProcessing.develop(jpeg.width, jpeg.height, r, g, b,
                SonyProfile.reference(R1ColorMode.STANDARD), 1f, IspSettings(), iso, false, null) { false }.pixels
        }
        val clean = develop(false, 160)
        fun error(result: IntArray): Double = result.indices.sumOf { i ->
            (0..2).sumOf { c ->
                abs(((result[i] ushr (8*c)) and 255) - ((clean[i] ushr (8*c)) and 255)).toDouble()
            }
        } / (3 * clean.size)
        val before = error(develop(true, 160))
        val after = error(develop(true, 1600))
        println("F828 scene, injected chroma noise: MAE $before -> $after")
        assertTrue(after < before)
    }

    @Test fun gradationEffectsAndFlashBypass() {
        fun run(values: FloatArray, flash: Boolean = false, effect: PictureEffect = PictureEffect.OFF) =
            CyberShotProcessing.develop(values.size, 1, values.copyOf(), values.copyOf(), values.copyOf(),
                SonyProfile.reference(R1ColorMode.STANDARD), 1f, IspSettings(contrast = 2, effect = effect),
                null, flash, null) { false }
        val backlit = FloatArray(100) { if (it < 80) 0.025f else 0.9f }
        val corrected = run(backlit)
        val bypassed = run(backlit, flash = true)
        assertTrue(corrected.gradation > 0)
        assertEquals(0f, bypassed.gradation, 0f)
        assertTrue(corrected.meanLuma > bypassed.meanLuma)
        assertTrue(run(FloatArray(100) { 0.1f + it * 0.0005f }).gradation < 0)
        val mono = run(backlit, effect = PictureEffect.MONO).pixels[0]
        assertEquals(mono and 255, (mono ushr 16) and 255)
        val sepia = run(backlit, effect = PictureEffect.SEPIA).pixels[0]
        assertTrue((sepia and 255) < ((sepia ushr 16) and 255))
    }

    @Test fun realCapture() {
        val bytes = javaClass.getResourceAsStream("/sample_r1.sr2")!!.use { it.readBytes() }
        compare(bytes, R1ColorMode.REAL, 4.99)
    }

    @Test fun standardCapture() {
        val path = System.getProperty("mamimi.r1standard")
        assumeTrue(!path.isNullOrBlank())
        compare(File(path!!).readBytes(), R1ColorMode.STANDARD, 10.08)
    }

    private fun compare(bytes: ByteArray, mode: R1ColorMode, baseline: Double) {
        val raw = Sr2Parser.parse(bytes)
        val m = raw.metadata
        assertEquals(mode, m.exif?.creativeStyle)
        assertEquals(R1ColorMode.entries.toSet(), m.profiles.keys)
        for ((key, profile) in m.profiles) {
            val reference = SonyProfile.reference(key)
            for (i in 0..4095) assertEquals(reference.encode(i/4095f), profile.encode(i/4095f), 0f)
            if (mode == R1ColorMode.REAL) assertArrayEquals(reference.matrix, profile.matrix, 0f)
        }
        val result = R1Pipeline.render(raw, IspSettings(colorMode = mode))
        val jpeg = BitmapFactory.decodeByteArray(bytes, m.previewOffset, m.previewLength)
        assertEquals(640, jpeg.width)
        assertEquals(424, jpeg.height)
        val ref = IntArray(jpeg.width * jpeg.height)
        jpeg.getPixels(ref, 0, jpeg.width, 0, 0, jpeg.width, jpeg.height)
        val expected = patches(ref, jpeg.width, jpeg.height)
        val actual = patches(result.pixels, result.width, result.height)
        val error = actual.indices.sumOf { abs(actual[it] - expected[it]) } / actual.size
        println("Sony $mode RGB patch MAE $error vs previous default $baseline")
        for (options in listOf(IspSettings(meter = Meter.MULTI), IspSettings(lens = Lens.ZOOM),
            IspSettings(sensor = CcdSensor.F828, mosaic = true), IspSettings(sensor = CcdSensor.V3, mosaic = true))) {
            val variant = R1Pipeline.render(raw, options.copy(colorMode = mode))
            val values = patches(variant.pixels, variant.width, variant.height)
            val mae = values.indices.sumOf { abs(values[it]-expected[it]) } / values.size
            println("Sony $mode ${options.lens}/${options.meter}/${options.sensor} MAE $mae gain=${variant.exposureGain}")
            assertTrue(mae.isFinite() && mae < 65)
        }
        assertTrue("RGB patch MAE $error", error < baseline)
    }

    // Normalized image coordinates, 40 x 26 patches. Avoid scoring JPEG block noise
    // or subpixel registration as differences in the camera colour response.
    private fun patches(pixels: IntArray, w: Int, h: Int): DoubleArray {
        val values = DoubleArray(40*26*3)
        for (y in 0 until 26) for (x in 0 until 40) {
            val x0 = (x*w/40.0).roundToInt()
            val x1 = ((x+1)*w/40.0).roundToInt()
            val y0 = (y*h/26.0).roundToInt()
            val y1 = ((y+1)*h/26.0).roundToInt()
            val k = (y*40+x)*3
            for (j in y0 until y1) for (i in x0 until x1) {
                val p = pixels[j*w+i]
                for (c in 0..2) values[k+c] += ((p ushr (8*c)) and 255).toDouble()
            }
            for (c in 0..2) values[k+c] /= ((x1-x0)*(y1-y0)).toDouble()
        }
        return values
    }
}
