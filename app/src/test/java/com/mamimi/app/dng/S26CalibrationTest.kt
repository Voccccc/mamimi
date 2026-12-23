package com.mamimi.app.dng

import android.graphics.BitmapFactory
import com.mamimi.app.isp.*
import java.io.File
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34])
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class S26CalibrationTest {
    @Test fun portraitLinearDng() {
        val path = System.getProperty("mamimi.s26")
        assumeTrue(!path.isNullOrBlank())
        val bytes = File(path!!).readBytes()
        val file = DngParser.parse(bytes)
        val meta = file.metadata
        assertEquals("Galaxy S26 Ultra",meta.model)
        assertEquals(6,meta.orientation)
        assertEquals(12,meta.bitDepth)
        assertTrue(meta.supportsS26Meter)
        assertFalse(meta.copy(focalLengthMm = 8.0).supportsS26Meter)
        assertFalse(meta.copy(compression = 52546).supportsS26Meter)
        assertEquals(.978516f,meta.cameraCalibration1!![0],.00001f)
        assertEquals(.984375f,meta.cameraCalibration2!![8],.00001f)
        val folder = File("build/calibration").apply { mkdirs() }
        val raw = File.createTempFile("s26", ".raw",folder)
        try {
            val proxy = raw.outputStream().buffered(262144).use { DngDecoder.decode(file,full=it) }
            assertEquals(72000000L,raw.length())
            val original = DngPipeline.render(proxy,IspSettings())
            val settings = IspSettings(meter = Meter.S26)
            val calibrated = DngPipeline.render(proxy,settings)
            val gain = calibrated.exposureGain
            // Fixture-specific full-size SubIFD. Decode at half scale to match the proxy.
            val reference = BitmapFactory.decodeByteArray(bytes,2336,2922249,
                BitmapFactory.Options().apply { inSampleSize = 2 })
            val pixels = IntArray(reference.width*reference.height)
            reference.getPixels(pixels,0,reference.width,0,0,reference.width,reference.height)
            reference.recycle()
            val expected = OrientationTransform.apply(pixels,2000,1500,6).pixels
            fun luma(p: Int) = .2126*((p ushr 16) and 255)+.7152*((p ushr 8) and 255)+.0722*(p and 255)
            fun error(actual: IntArray): Double {
                var total = 0.0
                for (y in 0 until 2000 step 25) for (x in 0 until 1500 step 25) {
                    var sum = 0.0
                    for (j in y until y+25) for (i in x until x+25) {
                        val k = j*1500+i
                        sum += luma(actual[k])-luma(expected[k])
                    }
                    total += abs(sum)
                }
                return total/actual.size
            }
            val before = error(original.pixels)
            val after = error(calibrated.pixels)
            println("S26 proxy luma MAE $before -> $after")
            assertTrue(after < before && after < 6.0)
            println("S26 gain=$gain multi=${DngPipeline.render(proxy,IspSettings(meter=Meter.MULTI)).exposureGain} weight=${DngColour.weight(meta,DngPipeline.wbGains(meta))} m=${DngPipeline.colourMatrix(meta).contentToString()}")
            val output = File(folder,"S26-Standard.jpg")
            output.outputStream().use { FullDngExport.writeJpeg(raw,meta,settings,gain,it) }
            val jpeg = BitmapFactory.decodeFile(output.path)
            assertEquals(3000,jpeg.width)
            assertEquals(4000,jpeg.height)
            jpeg.recycle()
        } finally {
            raw.delete()
        }
    }
}
