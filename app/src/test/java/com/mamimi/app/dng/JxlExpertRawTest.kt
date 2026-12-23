package com.mamimi.app.dng

import com.mamimi.app.isp.IspSettings
import com.mamimi.app.isp.RenderResult
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import kotlin.math.abs

/**
 * Real Samsung Expert RAW JPEG XL DNG tests (Galaxy S24 Ultra, DNG 1.7, compression 52546,
 * 4000×3000 LinearRaw, one JXL-container strip). The 12 MP S26 Ultra Expert RAW files use the
 * same construction. Raw pixel vectors below were decoded independently with imagecodecs/libjxl.
 */
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34])
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class JxlExpertRawTest {

    @Test
    fun fullResolutionPortraitJpeg12MP() {
        requireNativeJxl()
        checkFullExport(expertFile, 3000, 4000)
    }

    @Test
    fun fullResolutionPortraitJpeg50MP() {
        requireNativeJxl()
        val fixture = System.getProperty("mamimi.expertraw50")
        assumeTrue(!fixture.isNullOrBlank())
        checkFullExport(DngParser.parse(File(fixture!!).readBytes()), 6112, 8152)
    }

    private fun checkFullExport(file: DngFile, width: Int, height: Int) {
        val raw = File.createTempFile("mamimi-test", ".raw")
        val jpeg = File.createTempFile("mamimi-test", ".jpg")
        try {
            val preview = raw.outputStream().buffered(262144).use { DngDecoder.decode(file, full = it) }
            assertEquals(width.toLong() * height * 6, raw.length())
            val settings = IspSettings(colorMode = com.mamimi.app.isp.R1ColorMode.VIVID,
                mosaic = true, lens = com.mamimi.app.isp.Lens.ZOOM, meter = com.mamimi.app.isp.Meter.MULTI,
                sensor = if (width == 3000) com.mamimi.app.isp.CcdSensor.V3 else com.mamimi.app.isp.CcdSensor.F828)
            val gain = DngPipeline.render(preview, settings).exposureGain
            println("EXPERTRAW_$width baseline=${file.metadata.baselineExposure} gain=$gain weight=${DngColour.weight(file.metadata,DngPipeline.wbGains(file.metadata))}")
            jpeg.outputStream().use { FullDngExport.writeJpeg(raw, file.metadata, settings, gain, it) }
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(jpeg.path, bounds)
            assertEquals(width, bounds.outWidth)
            assertEquals(height, bounds.outHeight)
            if (width == 3000) {
                // The final sensor sample is skipped entirely by the step-2 preview.
                java.io.RandomAccessFile(raw, "r").use { input ->
                    input.seek(raw.length() - 6)
                    val last = IntArray(3) { input.read() or (input.read() shl 8) }
                    assertArrayEquals(intArrayOf(218, 402, 213), last)
                }
            }
            val options = android.graphics.BitmapFactory.Options().apply { inSampleSize = 8 }
            val decoded = android.graphics.BitmapFactory.decodeFile(jpeg.path, options)
            assertEquals("image/jpeg", options.outMimeType)
            assertEquals(width / 8, decoded.width)
            assertEquals(height / 8, decoded.height)
            val levels = (0 until decoded.height step 8).map {
                lumaOf(decoded.getPixel(decoded.width / 2, it))
            }
            assertTrue(levels.max() - levels.min() > 15)
            decoded.recycle()
        } finally {
            raw.delete()
            jpeg.delete()
        }
    }

    companion object {
        private fun resourceBytes(name: String): ByteArray {
            val loader = JxlExpertRawTest::class.java.classLoader ?: ClassLoader.getSystemClassLoader()
            val stream = loader.getResourceAsStream(name) ?: error("$name missing from test resources")
            return stream.use { it.readBytes() }
        }

        private val expertBytes: ByteArray by lazy { resourceBytes("sample_expertraw_s24.dng") }
        private val expertFile: DngFile by lazy { DngParser.parse(expertBytes) }
        private val expertCache: DngLinearImage by lazy {
            DngDecoder.decode(expertFile, maxLongEdge = 2048)
        }
        private val expertDefault: RenderResult by lazy {
            DngPipeline.render(expertCache, IspSettings())
        }
        private val step2Samples: ShortArray by lazy {
            val f = expertFile
            JxlNative.decode(
                data = f.data, offset = f.stripOffset(0), length = f.stripByteCount(0),
                width = 4000, height = 3000, channels = 3, bits = 16, step = 2, rowPhase = 0
            )
        }

        private fun lumaOf(pixel: Int): Double {
            val r = (pixel ushr 16) and 0xFF
            val g = (pixel ushr 8) and 0xFF
            val b = pixel and 0xFF
            return 0.2126 * r + 0.7152 * g + 0.0722 * b
        }

        private fun rgbAt(samples: ShortArray, width: Int, x: Int, y: Int): IntArray {
            val i = (y * width + x) * 3
            return intArrayOf(
                samples[i].toInt() and 0xFFFF,
                samples[i + 1].toInt() and 0xFFFF,
                samples[i + 2].toInt() and 0xFFFF
            )
        }
    }

    private fun requireNativeJxl() {
        assumeTrue(
            "Host native JPEG XL library not built; run `cargo build --release` in native/jxl",
            JxlNative.isAvailable
        )
    }

    @Test
    fun nativeDecoderIsLoaded() {
        requireNativeJxl()
        val version = JxlNative.version()
        assertTrue("unexpected native version: $version", version.contains("jxl-oxide"))
        assertTrue(version.contains("mamimi_jxl"))
    }

    @Test
    fun jxlNativeDecodesExactRawSamplesFromExpertRawDng() {
        requireNativeJxl()
        val f = expertFile
        val width = f.width
        val height = f.height
        val samples = JxlNative.decode(
            data = f.data, offset = f.stripOffset(0), length = f.stripByteCount(0),
            width = width, height = height, channels = 3, bits = f.metadata.bitDepth,
            step = 1, rowPhase = 0
        )
        assertEquals(width * height * 3, samples.size)

        // Independently decoded with imagecodecs/libjxl (default color encoding = raw samples).
        assertArrayEquals(intArrayOf(107, 278, 95), rgbAt(samples, width, 0, 0))
        assertArrayEquals(intArrayOf(109, 293, 83), rgbAt(samples, width, 10, 10))
        assertArrayEquals(intArrayOf(28, 64, 32), rgbAt(samples, width, 2000, 1500))
        assertArrayEquals(intArrayOf(218, 402, 213), rgbAt(samples, width, 3999, 2999))
    }

    @Test
    fun jxlNativeSubsamplesAtEvenStep() {
        requireNativeJxl()
        val step2 = step2Samples
        assertEquals(2000 * 1500 * 3, step2.size)
        // Native step-2 proxy pixel (x,y) samples full-res (2x, 2y).
        assertArrayEquals(intArrayOf(109, 293, 83), rgbAt(step2, 2000, 5, 5))
        assertArrayEquals(intArrayOf(28, 64, 32), rgbAt(step2, 2000, 1000, 750))
        // Proxy (1999,1499) samples full-res (3998,2998), not the last full-res pixel.
        assertArrayEquals(intArrayOf(216, 399, 211), rgbAt(step2, 2000, 1999, 1499))
    }

    @Test
    fun jxlDecoderRejectsGarbageAndGeometryMismatch() {
        requireNativeJxl()
        val f = expertFile
        val garbage = assertThrows(DngFormatException::class.java) {
            JxlNative.decode(
                data = f.data, offset = f.stripOffset(0), length = 4096,
                width = 4000, height = 3000, channels = 3, bits = 16, step = 2, rowPhase = 0
            )
        }
        assertTrue(garbage.message!!.contains("JPEG XL"))

        val mismatch = assertThrows(DngFormatException::class.java) {
            JxlNative.decode(
                data = f.data, offset = f.stripOffset(0), length = f.stripByteCount(0),
                width = 3998, height = 3000, channels = 3, bits = 16, step = 2, rowPhase = 0
            )
        }
        assertTrue(mismatch.message!!.contains("expected 3998×3000"))
    }

    @Test
    fun expertRawDngDecodesToCacheAndRendersWithOrientation() {
        requireNativeJxl()
        val meta = expertCache.metadata
        assertEquals("Galaxy S24 Ultra", meta.model)
        assertEquals(52546, meta.compression)
        assertEquals(16, meta.bitDepth)
        assertEquals(6, meta.orientation)
        assertEquals(4000, meta.width)
        assertEquals(3000, meta.height)

        // 4000×3000 -> ceil(4000/2048) = 2 -> 2000×1500 cache.
        assertEquals(2000, expertCache.width)
        assertEquals(1500, expertCache.height)
        assertEquals(2000 * 1500 * 3, expertCache.rgb.size)
        val off = expertCache.offset(5, 5)
        assertEquals(109f / 65535f, expertCache.rgb[off], 1e-6f)
        assertEquals(293f / 65535f, expertCache.rgb[off + 1], 1e-6f)
        assertEquals(83f / 65535f, expertCache.rgb[off + 2], 1e-6f)

        // DNG Orientation 6 rotates the output: 2000×1500 -> 1500×2000.
        val result = expertDefault
        assertEquals(1500, result.width)
        assertEquals(2000, result.height)
        assertEquals(1500 * 2000, result.pixels.size)
        var badAlpha = 0
        var minLuma = Int.MAX_VALUE
        var maxLuma = Int.MIN_VALUE
        for (p in result.pixels) {
            if (((p ushr 24) and 0xFF) != 0xFF) badAlpha++
            val l = lumaOf(p).toInt()
            if (l < minLuma) minLuma = l
            if (l > maxLuma) maxLuma = l
        }
        assertEquals(0, badAlpha)
        assertTrue("image appears uniform (min=$minLuma max=$maxLuma)", maxLuma - minLuma > 20)
        assertTrue(
            "Expert RAW meanLuma ${result.meanLuma} should be in 0.20..0.55",
            result.meanLuma in 0.20f..0.55f
        )

        // Save a full-quality preview of the real Expert RAW decode for visual review.
        val target = File(System.getProperty("user.dir"), "screenshots/mamimi_expertraw_s24_render.png")
        target.parentFile?.mkdirs()
        writePng(target, result.width, result.height, result.pixels)
        println(
            "EXPERTRAW_RENDER ${result.width}x${result.height} meanLuma=${result.meanLuma} " +
                "decodeMs=${expertCache.decodeTimeMs} renderMs=${result.renderTimeMs} png=${target.absolutePath}"
        )

        // Vivid mode changes the output; rendering is deterministic.
        val vivid = DngPipeline.render(expertCache, IspSettings(colorMode = com.mamimi.app.isp.R1ColorMode.VIVID))
        assertFalse(result.pixels.contentEquals(vivid.pixels))
        val again = DngPipeline.render(expertCache, IspSettings())
        assertTrue(result.pixels.contentEquals(again.pixels))
    }

    @Test
    fun jpegXlAboveFiftyMegapixelsIsRejectedBeforeDecoding() {
        // Re-label the 12 MP fixture as 16000×12000 (192 MP, within the parser cap but above the
        // 55 MP JXL decoder limit) without needing a 200 MP file: the guard must fire before any
        // JXL decode is attempted.
        val mutated = expertBytes.copyOf()
        val ifd0 = u32Le(mutated, 4).toInt()
        val count = u16Le(mutated, ifd0)
        var patchedWidth = false
        var patchedHeight = false
        var patchedRows = false
        for (i in 0 until count) {
            val e = ifd0 + 2 + i * 12
            when (u16Le(mutated, e)) {
                0x0100 -> {
                    writeU32Le(mutated, e + 8, 16000); patchedWidth = true
                }
                0x0101 -> {
                    writeU32Le(mutated, e + 8, 12000); patchedHeight = true
                }
                0x0116 -> {
                    writeU32Le(mutated, e + 8, 12000); patchedRows = true
                }
            }
        }
        assertTrue(patchedWidth && patchedHeight && patchedRows)
        val parsed = DngParser.parse(mutated)
        assertEquals(16000, parsed.width)
        assertEquals(12000, parsed.height)
        assertEquals(52546, parsed.metadata.compression)

        requireNativeJxl()
        val error = assertThrows(DngFormatException::class.java) {
            DngDecoder.decode(parsed, maxLongEdge = 2048)
        }
        val msg = error.message!!
        assertTrue(msg, msg.contains("JPEG XL"))
        assertTrue(msg, msg.contains("16000×12000"))
        assertTrue(msg, msg.contains("55 MP"))
        assertTrue(msg, msg.contains("200 MP"))
    }

    @Test(timeout = 300_000)
    fun fiftyMegapixelExpertRawDngDecodesWhenExternalFixtureIsProvided() {
        // The 64 MB, 8152×6112 Expert RAW sample is not redistributed in this repo. Point
        // -Pmamimi.expertraw50=<file.dng> at it to run this optional check.
        val fixture = System.getProperty("mamimi.expertraw50")
        assumeTrue("mamimi.expertraw50 fixture not provided", !fixture.isNullOrBlank() && File(fixture!!).isFile)
        requireNativeJxl()
        val bytes = File(fixture!!).readBytes()
        val file = DngParser.parse(bytes)
        val meta = file.metadata
        assertEquals(8152, meta.width)
        assertEquals(6112, meta.height)
        assertEquals(14, meta.bitDepth)
        assertEquals(52546, meta.compression)
        assertEquals(34892, meta.photometricInterpretation)
        assertEquals(6, meta.orientation)
        assertEquals(16383, meta.whiteLevel[0])
        assertEquals("1.7", meta.dngVersionString)

        // 8152×6112 -> step ceil(8152/2048)=4 -> 2038×1528 proxy. Samples are scaled to 14-bit.
        val step4 = JxlNative.decode(
            data = bytes, offset = file.stripOffset(0), length = file.stripByteCount(0),
            width = 8152, height = 6112, channels = 3, bits = 14, step = 4, rowPhase = 0
        )
        assertEquals(2038 * 1528 * 3, step4.size)
        assertArrayEquals(intArrayOf(69, 120, 57), rgbAt(step4, 2038, 0, 0))
        assertArrayEquals(intArrayOf(140, 261, 145), rgbAt(step4, 2038, 1000, 750))

        val cache = DngDecoder.decode(file, maxLongEdge = 2048)
        assertEquals(2038, cache.width)
        assertEquals(1528, cache.height)
        val off = cache.offset(0, 0)
        assertEquals(69f / 16383f, cache.rgb[off], 1e-5f)
        assertEquals(120f / 16383f, cache.rgb[off + 1], 1e-5f)
        assertEquals(57f / 16383f, cache.rgb[off + 2], 1e-5f)

        val result = DngPipeline.render(cache, IspSettings())
        // Orientation 6 rotates 2038×1528 -> 1528×2038.
        assertEquals(1528, result.width)
        assertEquals(2038, result.height)
        var minLuma = Int.MAX_VALUE
        var maxLuma = Int.MIN_VALUE
        for (p in result.pixels) {
            val l = lumaOf(p).toInt()
            if (l < minLuma) minLuma = l
            if (l > maxLuma) maxLuma = l
        }
        assertTrue("image appears uniform (min=$minLuma max=$maxLuma)", maxLuma - minLuma > 20)
        assertTrue(
            "50 MP Expert RAW meanLuma ${result.meanLuma} should be in 0.20..0.55",
            result.meanLuma in 0.20f..0.55f
        )
        val target = File(System.getProperty("user.dir"), "screenshots/mamimi_expertraw_s24_50mp_render.png")
        target.parentFile?.mkdirs()
        writePng(target, result.width, result.height, result.pixels)
        println(
            "EXPERTRAW_50MP ${result.width}x${result.height} meanLuma=${result.meanLuma} " +
                "decodeMs=${cache.decodeTimeMs} renderMs=${result.renderTimeMs} png=${target.absolutePath}"
        )
    }

    /** Minimal RGB8 PNG writer (no java.awt on the Android unit-test classpath). */
    private fun writePng(file: File, width: Int, height: Int, argb: IntArray) {
        fun be32(out: DataOutputStream, v: Int) {
            out.writeInt(v)
        }
        fun chunk(type: String, data: ByteArray): ByteArray {
            val body = ByteArrayOutputStream()
            body.write(type.toByteArray(Charsets.US_ASCII))
            body.write(data)
            val bytes = body.toByteArray()
            val crc = CRC32().apply { update(bytes) }.value.toInt()
            val out = ByteArrayOutputStream()
            DataOutputStream(out).use { dos ->
                be32(dos, data.size)
                dos.write(bytes)
                be32(dos, crc)
            }
            return out.toByteArray()
        }

        val raw = ByteArray(height * (1 + width * 3))
        var p = 0
        for (y in 0 until height) {
            raw[p++] = 0 // filter: none
            val row = y * width
            for (x in 0 until width) {
                val c = argb[row + x]
                raw[p++] = ((c ushr 16) and 0xFF).toByte()
                raw[p++] = ((c ushr 8) and 0xFF).toByte()
                raw[p++] = (c and 0xFF).toByte()
            }
        }
        val compressed = ByteArrayOutputStream()
        DeflaterOutputStream(compressed).use { it.write(raw) }
        val ihdr = ByteArrayOutputStream()
        DataOutputStream(ihdr).use { dos ->
            be32(dos, width)
            be32(dos, height)
            dos.writeByte(8) // bit depth
            dos.writeByte(2) // truecolour
            dos.writeByte(0)
            dos.writeByte(0)
            dos.writeByte(0)
        }
        FileOutputStream(file).use { out ->
            out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
            out.write(chunk("IHDR", ihdr.toByteArray()))
            out.write(chunk("IDAT", compressed.toByteArray()))
            out.write(chunk("IEND", ByteArray(0)))
        }
    }

    private fun u16Le(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)

    private fun u32Le(data: ByteArray, offset: Int): Long =
        (data[offset].toLong() and 0xFFL) or
            ((data[offset + 1].toLong() and 0xFFL) shl 8) or
            ((data[offset + 2].toLong() and 0xFFL) shl 16) or
            ((data[offset + 3].toLong() and 0xFFL) shl 24)

    private fun writeU32Le(data: ByteArray, offset: Int, value: Int) {
        data[offset] = (value and 0xFF).toByte()
        data[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        data[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        data[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }
}
