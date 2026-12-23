package com.mamimi.app.dng

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class DngParserTest {

    companion object {
        private fun resourceBytes(name: String): ByteArray {
            val loader = DngParserTest::class.java.classLoader ?: ClassLoader.getSystemClassLoader()
            val stream = loader.getResourceAsStream(name)
                ?: error("$name missing from test resources")
            return stream.use { it.readBytes() }
        }

        private val galaxyBytes: ByteArray by lazy { resourceBytes("sample_galaxy.dng") }
        private val gx10Bytes: ByteArray by lazy { resourceBytes("sample_gx10.dng") }
        private val expertRawBytes: ByteArray by lazy { resourceBytes("sample_expertraw_s24.dng") }
        private val galaxy: DngFile by lazy { DngParser.parse(galaxyBytes) }
        private val gx10: DngFile by lazy { DngParser.parse(gx10Bytes) }
        private val expertRaw: DngFile by lazy { DngParser.parse(expertRawBytes) }
    }

    private fun assertFloatClose(expected: Float, actual: Float, tolerance: Float = 1e-4f) {
        assertTrue("expected $expected but was $actual", abs(expected - actual) <= tolerance)
    }

    @Test
    fun rawSubIfdInheritsMainDirectoryOrientation() {
        // GX10 is big-endian and only the preview IFD carries Orientation.
        val copy = gx10Bytes.copyOf()
        val buffer = java.nio.ByteBuffer.wrap(copy)
        val root = buffer.getInt(4)
        val entry = (0 until buffer.getShort(root).toInt())
            .map { root + 2 + it * 12 }
            .first { buffer.getShort(it).toInt() == 0x0112 }
        buffer.putShort(entry + 8, 7)
        assertEquals(7, DngParser.parse(copy).metadata.orientation)
        buffer.putShort(entry + 8, 9)
        assertThrows(DngFormatException::class.java) { DngParser.parse(copy) }
    }

    private fun mutantWithCompression(compression: Int): ByteArray {
        val copy = galaxyBytes.copyOf()
        val ifd0 = u32Le(copy, 4).toInt()
        val count = u16Le(copy, ifd0)
        for (i in 0 until count) {
            val e = ifd0 + 2 + i * 12
            if (u16Le(copy, e) == 0x0103) {
                // SHORT count 1 is stored inline in the value field.
                copy[e + 8] = (compression and 0xFF).toByte()
                copy[e + 9] = ((compression ushr 8) and 0xFF).toByte()
                return copy
            }
        }
        error("compression tag not found")
    }

    private fun mutantWithTileTag(): ByteArray {
        val copy = galaxyBytes.copyOf()
        val ifd0 = u32Le(copy, 4).toInt()
        val count = u16Le(copy, ifd0)
        for (i in 0 until count) {
            val e = ifd0 + 2 + i * 12
            if (u16Le(copy, e) == 0x0100) {
                // Rename ImageWidth to TileWidth (0x0142); tile tags must be rejected up front.
                copy[e] = 0x42
                copy[e + 1] = 0x01
                return copy
            }
        }
        error("width tag not found")
    }

    @Test
    fun galaxyMetadataMatchesVerifiedTags() {
        val meta = galaxy.metadata
        assertEquals("Galaxy S23 Ultra", meta.model)
        assertEquals(3648, meta.width)
        assertEquals(2736, meta.height)
        assertArrayEquals(intArrayOf(12, 12, 12), meta.bitsPerSample)
        assertEquals(12, meta.bitDepth)
        assertEquals(7, meta.compression)
        assertEquals(34892, meta.photometricInterpretation)
        assertEquals(3, meta.samplesPerPixel)
        assertTrue(meta.isLinearRaw)
        assertEquals(3917051, meta.stripOffsets[0])
        assertEquals(27394621, meta.stripByteCounts[0])
        assertEquals(2736, meta.rowsPerStrip)
        assertEquals(3917051, galaxy.stripOffset(0))
        assertEquals(27394621, galaxy.stripByteCount(0))

        assertEquals(1, meta.orientation)
        assertEquals("1.6", meta.dngVersionString)
        assertArrayEquals(intArrayOf(1, 6, 0, 0), meta.dngVersion)

        val neutral = meta.asShotNeutral
        assertNotNull(neutral)
        assertEquals(3, neutral!!.size)
        assertFloatClose(509f / 1024f, neutral[0])
        assertFloatClose(1f, neutral[1])
        assertFloatClose(287f / 512f, neutral[2])

        assertNotNull(meta.forwardMatrix1)
        assertNotNull(meta.forwardMatrix2)
        assertNotNull(meta.colorMatrix1)
        assertNotNull(meta.colorMatrix2)
        val fm1 = meta.forwardMatrix1!!
        assertEquals(9, fm1.size)
        assertFloatClose(684f / 1024f, fm1[0], 1e-5f)
        assertFloatClose(112f / 1024f, fm1[1], 1e-5f)
        assertFloatClose(192f / 1024f, fm1[2], 1e-5f)
        assertFloatClose(-381f / 1024f, fm1[7], 1e-5f)
        assertFloatClose(1193f / 1024f, fm1[8], 1e-5f)
        val fm2 = meta.forwardMatrix2!!
        assertFloatClose(509f / 1024f, fm2[0], 1e-5f)
        assertFloatClose(1617f / 1024f, fm2[8], 1e-5f)
        val cm1 = meta.colorMatrix1!!
        assertFloatClose(734f / 1024f, cm1[0], 1e-5f)
        assertFloatClose(-144f / 1024f, cm1[1], 1e-5f)
        assertFloatClose(484f / 1024f, cm1[8], 1e-5f)
        assertEquals(21, meta.calibrationIlluminant1)
        assertEquals(17, meta.calibrationIlluminant2)

        assertTrue(meta.blackLevelRaw.size == 12)
        assertTrue("black levels should be zero", meta.blackLevel.all { it == 0 })
        assertArrayEquals(intArrayOf(4095, 4095, 4095), meta.whiteLevel)
        assertArrayEquals(intArrayOf(0, 0), meta.defaultCropOrigin)
        assertArrayEquals(intArrayOf(3648, 2736), meta.defaultCropSize)
        assertTrue(meta.cfaPattern == null)
        assertEquals("Galaxy S23 Ultra · 3648×2736 · 12-BIT · LINEAR DNG", meta.metadataSummary())
        assertTrue(meta.rawSummary().contains("LOSSLESS JPEG"))
    }

    @Test
    fun gx10RawImageIsSubIfdWithCfaMetadata() {
        val meta = gx10.metadata
        // GX10 is big-endian MM; IFD0 starts at byte offset 8, raw SubIFD[0] at 78614.
        assertEquals(8, ((gx10Bytes[4].toInt() and 0xFF) shl 24) or
            ((gx10Bytes[5].toInt() and 0xFF) shl 16) or
            ((gx10Bytes[6].toInt() and 0xFF) shl 8) or
            (gx10Bytes[7].toInt() and 0xFF))
        assertTrue("raw image must come from SubIFD[0], not IFD0", meta.rawIfdOffset == 78614)
        assertTrue("IFD0 160×120 thumbnail must not be selected", meta.width != 160 || meta.height != 120)

        assertEquals("SAMSUNG GX10", meta.model)
        assertEquals(3936, meta.width)
        assertEquals(2624, meta.height)
        assertEquals(12, meta.bitDepth)
        assertEquals(1, meta.compression)
        assertEquals(32803, meta.photometricInterpretation)
        assertEquals(1, meta.samplesPerPixel)
        assertTrue(meta.isCfa)
        assertEquals(137256, meta.stripOffsets[0])
        assertEquals(15492096, meta.stripByteCounts[0])
        assertEquals(2624, meta.rowsPerStrip)
        assertEquals("RGGB", meta.cfaPattern)
        assertArrayEquals(intArrayOf(2, 2), meta.cfaRepeatPatternDim)
        assertArrayEquals(intArrayOf(0, 1, 1, 2), meta.cfaPatternBytes)

        val neutral = meta.asShotNeutral
        assertNotNull(neutral)
        assertFloatClose(256f / 419f, neutral!![0])
        assertFloatClose(1f, neutral[1])
        assertFloatClose(256f / 292f, neutral[2])

        assertTrue(meta.blackLevel.all { it == 0 })
        assertEquals(4095, meta.whiteLevel[0])
        assertArrayEquals(intArrayOf(8, 8), meta.defaultCropOrigin)
        assertArrayEquals(intArrayOf(3872, 2592), meta.defaultCropSize)
        assertTrue("GX10 is big-endian MM", !meta.littleEndian)
        assertEquals("SAMSUNG GX10 · 3936×2624 · 12-BIT · CFA DNG", meta.metadataSummary())
        assertTrue(meta.rawSummary().contains("UNCOMPRESSED"))
    }

    @Test
    fun invalidTruncatedAndRandomBytesThrowDngFormatException() {
        assertThrows(DngFormatException::class.java) { DngParser.parse(ByteArray(0)) }
        assertThrows(DngFormatException::class.java) { DngParser.parse(ByteArray(7)) }
        val random = ByteArray(2048) { ((it * 73 + 19) and 0xFF).toByte() }
        assertThrows(DngFormatException::class.java) { DngParser.parse(random) }
        assertThrows(DngFormatException::class.java) { DngParser.parse(galaxyBytes.copyOf(64)) }
        assertThrows(DngFormatException::class.java) { DngParser.parse(galaxyBytes.copyOf(300_000)) }
        assertThrows(DngFormatException::class.java) { DngParser.parse(gx10Bytes.copyOf(200_000)) }
        assertThrows(DngFormatException::class.java) { DngParser.parse(galaxyBytes.copyOf(10)) }
    }

    @Test
    fun expertRawJpegXlMetadataParses() {
        val bytes = expertRawBytes
        val meta = expertRaw.metadata
        assertEquals("Galaxy S24 Ultra", meta.model)
        assertEquals("samsung", meta.make)
        assertEquals(4000, meta.width)
        assertEquals(3000, meta.height)
        assertArrayEquals(intArrayOf(16, 16, 16), meta.bitsPerSample)
        assertEquals(16, meta.bitDepth)
        assertEquals(52546, meta.compression)
        assertEquals(34892, meta.photometricInterpretation)
        assertEquals(3, meta.samplesPerPixel)
        assertTrue(meta.isLinearRaw)
        assertEquals(6, meta.orientation)
        assertEquals(3479859, meta.stripOffsets[0])
        assertEquals(18987331, meta.stripByteCounts[0])
        assertEquals(3000, meta.rowsPerStrip)
        assertEquals("1.7", meta.dngVersionString)
        assertArrayEquals(intArrayOf(1, 7, 0, 0), meta.dngVersion)
        assertEquals(22467374, bytes.size)

        assertArrayEquals(intArrayOf(65535, 65535, 65535), meta.whiteLevel)
        assertTrue(meta.blackLevel.all { it == 0 })
        assertArrayEquals(intArrayOf(4000, 3000), meta.defaultCropSize)

        val neutral = meta.asShotNeutral
        assertNotNull(neutral)
        assertFloatClose(257f / 512f, neutral!![0])
        assertFloatClose(1f, neutral[1])
        assertFloatClose(577f / 1024f, neutral[2])

        val fm1 = meta.forwardMatrix1
        assertNotNull(fm1)
        assertEquals(9, fm1!!.size)
        assertFloatClose(640f / 1024f, fm1[0], 1e-5f)
        assertNotNull(meta.forwardMatrix2)
        assertNotNull(meta.colorMatrix1)
        assertFloatClose(776f / 1024f, meta.colorMatrix1!![0], 1e-5f)

        // The JXL container signature box starts the raw strip.
        val strip = bytes.copyOfRange(meta.stripOffsets[0], meta.stripOffsets[0] + 16)
        assertArrayEquals(
            intArrayOf(0, 0, 0, 0x0C, 0x4A, 0x58, 0x4C, 0x20, 0x0D, 0x0A, 0x87, 0x0A),
            IntArray(12) { strip[it].toInt() and 0xFF }
        )
        assertTrue(meta.metadataSummary().startsWith("Galaxy S24 Ultra · 4000×3000 · 16-BIT"))
        assertTrue(meta.rawSummary().contains("JPEG XL"))
    }

    @Test
    fun deflateLossyAndTilesProduceClearMessages() {
        val deflate = assertThrows(DngFormatException::class.java) {
            DngParser.parse(mutantWithCompression(8))
        }
        assertTrue(deflate.message!!.contains("Deflate"))
        assertEquals(DngParser.DEFLATE_MESSAGE, deflate.message)

        val lossy = assertThrows(DngFormatException::class.java) {
            DngParser.parse(mutantWithCompression(6))
        }
        assertTrue(lossy.message!!.contains("Lossy JPEG"))
        assertEquals(DngParser.LOSSY_JPEG_MESSAGE, lossy.message)

        val tiles = assertThrows(DngFormatException::class.java) {
            DngParser.parse(mutantWithTileTag())
        }
        assertEquals(DngParser.TILES_MESSAGE, tiles.message)
    }

    @Test
    fun rawInputDetectorDispatchesAndRejectsUnsupportedContainers() {
        assertEquals(RawContainer.DNG, RawInputDetector.detect("sample_galaxy.dng", galaxyBytes))
        assertEquals(RawContainer.DNG, RawInputDetector.detect("renamed.bin", galaxyBytes))
        assertEquals(RawContainer.DNG, RawInputDetector.detect("thing.dng", ByteArray(8)))
        assertThrows(DngFormatException::class.java) {
            RawInputDetector.detect("file.srw", ByteArray(16))
        }
        val srwError = assertThrows(DngFormatException::class.java) {
            RawInputDetector.detect("file.srw", ByteArray(16))
        }
        assertTrue(srwError.message!!.contains("Unsupported"))
        assertTrue(srwError.message!!.contains(".SR2"))
        assertTrue(srwError.message!!.contains("DNG"))
    }

    private fun u16Le(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)

    private fun u32Le(data: ByteArray, offset: Int): Long =
        (data[offset].toLong() and 0xFFL) or
            ((data[offset + 1].toLong() and 0xFFL) shl 8) or
            ((data[offset + 2].toLong() and 0xFFL) shl 16) or
            ((data[offset + 3].toLong() and 0xFFL) shl 24)
}
