package com.mamimi.app.isp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.zip.CRC32

class Sr2ParserTest {

    companion object {
        private val sampleBytes: ByteArray by lazy {
            val loader = Sr2ParserTest::class.java.classLoader ?: ClassLoader.getSystemClassLoader()
            val stream = loader.getResourceAsStream("sample_r1.sr2")
                ?: error("sample_r1.sr2 missing from test resources")
            stream.use { it.readBytes() }
        }

        private val parsed: R1RawFile by lazy { Sr2Parser.parse(sampleBytes) }
    }

    @Test
    fun sampleContainerAndRawSubIfdTagsMatchVerifiedFacts() {
        val meta = parsed.metadata
        assertEquals("SONY", meta.make)
        assertEquals("DSC-R1", meta.model)

        assertEquals(3984, meta.rawWidth)
        assertEquals(2608, meta.rawHeight)
        assertEquals(14, meta.bitsPerSample)
        assertEquals("GRBG", meta.cfaPattern)
        assertEquals(1, meta.compression)
        assertEquals(254944, meta.stripOffset)
        assertEquals(2608, meta.rowsPerStrip)
        assertEquals(20780544, meta.stripByteCount)
        assertEquals(0, meta.sonyRawFileType)

        assertEquals(1358, meta.previewOffset)
        assertEquals(145173, meta.previewLength)

        assertArrayEquals(intArrayOf(16, 8, 3904, 2600), meta.cropRect)
        assertEquals(20780544, parsed.rawStrip.size)
    }

    @Test
    fun sr2PrivateDecryptionStartsWithExpectedIfdAndExposesMetadata() {
        val meta = parsed.metadata
        assertEquals(230734, meta.sr2PrivateOffset)
        assertEquals(230812, meta.sr2SubIfdOffset)
        assertEquals(11932, meta.sr2SubIfdLength)
        assertEquals(0x3e01be63, meta.sr2SubIfdKey)

        assertEquals(101, meta.decryptedEntryCount)
        assertArrayEquals(
            byteArrayOf(0x65, 0x00, 0x00, 0x73),
            meta.decryptedSubIfd.copyOfRange(0, 4)
        )

        // Direct keystream call must reproduce the parser's decrypted block.
        val direct = SonySr2Crypto.decrypt(
            sampleBytes,
            meta.sr2SubIfdOffset,
            meta.sr2SubIfdLength,
            meta.sr2SubIfdKey
        )
        assertArrayEquals(meta.decryptedSubIfd, direct)
        assertArrayEquals(byteArrayOf(0x65, 0x00, 0x00, 0x73), direct.copyOfRange(0, 4))

        // BlackLevel order [R, G1, G2, B]
        assertArrayEquals(intArrayOf(514, 511, 512, 513), meta.blackLevel)
        // WB order [G1, R, B, G2]
        assertArrayEquals(intArrayOf(256, 500, 385, 256), meta.asShotWb)
        assertArrayEquals(intArrayOf(256, 500, 385, 256), meta.autoWb)
        // Presets order [R, G, B]
        assertArrayEquals(intArrayOf(519, 256, 371), meta.wbPresets[WbPreset.DAYLIGHT])
        assertArrayEquals(intArrayOf(586, 256, 314), meta.wbPresets[WbPreset.CLOUDY])
        assertArrayEquals(intArrayOf(335, 256, 625), meta.wbPresets[WbPreset.TUNGSTEN])
        assertArrayEquals(intArrayOf(591, 256, 319), meta.wbPresets[WbPreset.FLASH])
        assertArrayEquals(intArrayOf(421, 256, 479), meta.wbPresets[WbPreset.K4500])
        assertArrayEquals(intArrayOf(491, 256, 552), meta.wbPresets[WbPreset.FLUORESCENT])
    }

    @Test
    fun optionalExifIsParsedAndFormatted() {
        val meta = parsed.metadata
        val exif = meta.exif
        assertNotNull(exif)
        assertEquals(160, exif!!.iso)
        assertEquals("1/400s", exif.formatExposure())
        assertEquals("f/4.8", exif.formatFNumber())
        assertEquals("DSC-R1 · ISO 160 · 1/400s · f/4.8", meta.metadataSummary())
        assertEquals("3984×2608 RAW · 14-BIT · GRBG", meta.rawSummary())
    }

    @Test
    fun rawDecodeSanityChecksumAndKnownPixels() {
        assertEquals(1285, parsed.pixelAt(0, 0))
        assertEquals(882, parsed.pixelAt(1, 0))
        assertEquals(848, parsed.pixelAt(0, 1))
        assertEquals(1326, parsed.pixelAt(1, 1))
        assertEquals(520, parsed.pixelAt(3983, 2607))

        // First 16 big-endian words at the origin recorded in 0x74c3.
        val expectedCropRow = intArrayOf(
            1524, 934, 1472, 926, 1456, 906, 1496, 930,
            1561, 967, 1529, 963, 1413, 935, 1501, 965
        )
        for (i in expectedCropRow.indices) {
            assertEquals(expectedCropRow[i], parsed.pixelAt(R1Pipeline.CROP_X0 + i, R1Pipeline.CROP_Y0))
        }

        // Verified strip statistics: min 459, max 16368, CRC32 0x407c2ac5.
        var min = Int.MAX_VALUE
        var max = Int.MIN_VALUE
        val strip = parsed.rawStrip
        var i = 0
        while (i < strip.size) {
            val word = ((strip[i].toInt() and 0xFF) shl 8) or (strip[i + 1].toInt() and 0xFF)
            if (word < min) min = word
            if (word > max) max = word
            i += 2
        }
        assertEquals(459, min)
        assertEquals(16368, max)

        val crc = CRC32()
        crc.update(strip)
        assertEquals(0x407c2ac5L, crc.value)
    }

    @Test
    fun invalidInputsThrowSr2FormatException() {
        assertThrows(Sr2FormatException::class.java) { Sr2Parser.parse(ByteArray(0)) }
        assertThrows(Sr2FormatException::class.java) { Sr2Parser.parse(ByteArray(7)) }

        val random = ByteArray(2048) { ((it * 73 + 19) and 0xFF).toByte() }
        assertThrows(Sr2FormatException::class.java) { Sr2Parser.parse(random) }

        // Truncated right after the header/IFD0 start.
        assertThrows(Sr2FormatException::class.java) { Sr2Parser.parse(sampleBytes.copyOf(64)) }
        // Enough for IFD0 but not for the raw strip.
        assertThrows(Sr2FormatException::class.java) { Sr2Parser.parse(sampleBytes.copyOf(300_000)) }

        // Valid TIFF but a different camera model must produce the clear R1-only message.
        val wrongModel = sampleBytes.copyOf()
        val modelOffset = 268 // verified IFD0 Model value offset (ASCII "DSC-R1\0")
        assertEquals("DSC-R1".toByteArray(Charsets.US_ASCII).toList(), wrongModel.copyOfRange(modelOffset, modelOffset + 6).toList())
        wrongModel[modelOffset + 5] = '2'.code.toByte() // "DSC-R2"
        val wrongError = assertThrows(Sr2FormatException::class.java) { Sr2Parser.parse(wrongModel) }
        assertTrue(wrongError.message == Sr2Parser.UNSUPPORTED_MESSAGE)
    }
}
