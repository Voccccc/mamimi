package com.mamimi.app.dng

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LosslessJpegDecoderTest {

    private data class FullGalaxyDecode(
        val info: LosslessJpegInfo,
        val at10: IntArray,
        val atCorner: IntArray,
        val firstPixel: IntArray,
        val callbacks: Long
    )

    companion object {
        private val galaxyBytes: ByteArray by lazy {
            val loader = LosslessJpegDecoderTest::class.java.classLoader ?: ClassLoader.getSystemClassLoader()
            val stream = loader.getResourceAsStream("sample_galaxy.dng")
                ?: error("sample_galaxy.dng missing from test resources")
            stream.use { it.readBytes() }
        }

        private val galaxy: DngFile by lazy { DngParser.parse(galaxyBytes) }

        private val fullDecode: FullGalaxyDecode by lazy {
            val meta = galaxy.metadata
            val offset = galaxy.stripOffset(0)
            val length = galaxy.stripByteCount(0)
            val at10 = IntArray(3)
            val atCorner = IntArray(3)
            val firstPixel = IntArray(3)
            var callbacks = 0L
            val info = LosslessJpegDecoder.decode(galaxyBytes, offset, length) { x, y, samples, count ->
                callbacks++
                if (x == 0 && y == 0) {
                    for (c in 0 until count) firstPixel[c] = samples[c]
                }
                if (x == 10 && y == 10) {
                    for (c in 0 until count) at10[c] = samples[c]
                }
                if (x == meta.width - 1 && y == meta.height - 1) {
                    for (c in 0 until count) atCorner[c] = samples[c]
                }
            }
            FullGalaxyDecode(info, at10, atCorner, firstPixel, callbacks)
        }
    }

    @Test
    fun galaxyFullResolutionDecodeMatchesRawpyVectorsAtKnownPixels() {
        val decode = fullDecode
        assertEquals(3648, decode.info.width)
        assertEquals(2736, decode.info.height)
        assertEquals(12, decode.info.precision)
        assertEquals(3, decode.info.components)
        assertEquals(3648L * 2736L, decode.callbacks)

        assertArrayEquals("RGB at (10,10)", intArrayOf(260, 615, 202), decode.at10)
        assertArrayEquals("RGB at (3647,2735)", intArrayOf(111, 230, 72), decode.atCorner)
        // Values are 12-bit camera-linear samples.
        for (c in 0 until 3) {
            assertTrue(decode.firstPixel[c] in 0..4095)
            assertTrue(decode.at10[c] in 0..4095)
            assertTrue(decode.atCorner[c] in 0..4095)
        }
    }

    @Test(timeout = 30_000)
    fun truncatedStreamThrowsTypedErrorInsteadOfHanging() {
        val offset = galaxy.stripOffset(0)
        val count = galaxy.stripByteCount(0)
        // Header + only ~200 KB of the ~27 MB entropy stream: must fail mid-decode, quickly.
        val truncatedLength = minOf(count, 200_000)
        val error = assertThrows(DngFormatException::class.java) {
            LosslessJpegDecoder.decode(galaxyBytes, offset, truncatedLength) { _, _, _, _ -> }
        }
        assertTrue(error.message!!.contains("Truncated") || error.message!!.contains("Malformed"))

        val random = ByteArray(4096) { ((it * 37 + 11) and 0xFF).toByte() }
        assertThrows(DngFormatException::class.java) {
            LosslessJpegDecoder.decode(random, 0, random.size) { _, _, _, _ -> }
        }
    }
}
