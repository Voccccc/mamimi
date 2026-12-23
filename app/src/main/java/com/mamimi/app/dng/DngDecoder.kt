package com.mamimi.app.dng

import kotlin.math.ceil
import java.io.OutputStream

/**
 * Decoded camera-space linear RGB cache. [rgb] is interleaved R,G,B floats normalised from raw
 * sensor values: `(v - black[c]) / (white[c] - black[c])`, clamped to 0..1. Orientation is NOT
 * applied here; [DngPipeline] rotates/flips only at pixel output time.
 */
class DngLinearImage(
    val width: Int,
    val height: Int,
    val rgb: FloatArray,
    val metadata: DngMetadata,
    val decodeTimeMs: Long,
    val suggestedExposureGain: Float? = null,
    val fixedGradation: Float? = null,
    val sensorStep: Int = 1,
    val sensorY: Int = 0
) {
    fun offset(x: Int, y: Int): Int = (y * width + x) * 3
    fun r(x: Int, y: Int): Float = rgb[offset(x, y)]
    fun g(x: Int, y: Int): Float = rgb[offset(x, y) + 1]
    fun b(x: Int, y: Int): Float = rgb[offset(x, y) + 2]
}

/**
 * Decodes the raw image of a parsed [DngFile] to a bounded proxy cache
 * (`max long edge ≤ maxLongEdge`). LinearRaw is subsampled while decoding for lossless JPEG;
 * CFA images are fully unpacked/demosaiced with a 2×2 block proxy and thinned by the same step.
 */
object DngDecoder {

    private const val MAX_CFA_PIXELS = 55_000_000L
    private const val MAX_LINEAR_PIXELS = 100_000_000L

    /**
     * jxl-oxide renders whole frames in memory. 55 MP covers the 12 MP (4000×3000) and
     * 50 MP (8152×6112) Expert RAW modes; 200 MP JXL files are rejected cleanly.
     */
    const val MAX_JXL_PIXELS = 55_000_000L

    private const val MAX_JXL_CHANNELS = 4

    fun decode(file: DngFile, maxLongEdge: Int = 2048, full: OutputStream? = null): DngLinearImage {
        try {
            return decodeInternal(file, maxLongEdge.coerceAtLeast(1), full)
        } catch (e: DngFormatException) {
            throw e
        } catch (e: Exception) {
            throw DngFormatException(
                "Could not decode DNG raw data: ${e.message ?: e.javaClass.simpleName}"
            )
        }
    }

    private fun decodeInternal(file: DngFile, maxLongEdge: Int, full: OutputStream?): DngLinearImage {
        val startNanos = System.nanoTime()
        val meta = file.metadata
        if (meta.orientation !in 1..8) {
            throw DngFormatException("Unsupported DNG orientation ${meta.orientation}; only 1–8 are supported.")
        }
        if (meta.width <= 0 || meta.height <= 0) {
            throw DngFormatException("Invalid DNG raw dimensions ${meta.width}×${meta.height}")
        }
        // Report the JPEG XL size limit before the generic LinearRaw pixel cap (200 MP JXL).
        if (meta.compression == DngParser.COMPRESSION_JPEG_XL) checkJxlPixelLimit(meta)
        val maxDim = maxOf(meta.width, meta.height)
        val step = maxOf(1, ceil(maxDim.toDouble() / maxLongEdge.toDouble()).toInt())
        val outW = (meta.width + step - 1) / step
        val outH = (meta.height + step - 1) / step
        if (outW <= 0 || outH <= 0 || outW.toLong() * outH.toLong() > Int.MAX_VALUE / 3L) {
            throw DngFormatException("Unsupported DNG proxy dimensions ${outW}×$outH")
        }

        val rgb = when (meta.photometricInterpretation) {
            DngParser.PHOTOMETRIC_LINEAR_RAW -> {
                if (meta.samplesPerPixel != 3) {
                    throw DngFormatException("Unsupported LinearRaw DNG: SamplesPerPixel must be 3")
                }
                if (meta.width.toLong() * meta.height.toLong() > MAX_LINEAR_PIXELS) {
                    throw DngFormatException(
                        "Unsupported DNG size: ${meta.width}×${meta.height} exceeds the linear decode limit"
                    )
                }
                when (meta.compression) {
                    DngParser.COMPRESSION_UNCOMPRESSED ->
                        decodeLinearUncompressed(file, step, outW, outH, full)
                    DngParser.COMPRESSION_LOSSLESS_JPEG ->
                        decodeLinearLosslessJpeg(file, step, outW, outH, full)
                    DngParser.COMPRESSION_JPEG_XL ->
                        decodeLinearJpegXl(file, step, outW, outH, full)
                    else -> throw DngFormatException(
                        "Unsupported DNG compression ${meta.compression} for LinearRaw data"
                    )
                }
            }
            DngParser.PHOTOMETRIC_CFA -> {
                if (meta.samplesPerPixel != 1) {
                    throw DngFormatException("Unsupported CFA DNG: SamplesPerPixel must be 1")
                }
                if (meta.width.toLong() * meta.height.toLong() > MAX_CFA_PIXELS) {
                    throw DngFormatException(
                        "Unsupported CFA DNG size: ${meta.width}×${meta.height} exceeds the 55 MP CFA decode cap"
                    )
                }
                val cfa = when (meta.compression) {
                    DngParser.COMPRESSION_UNCOMPRESSED -> decodeCfaUncompressed(file)
                    DngParser.COMPRESSION_LOSSLESS_JPEG -> decodeCfaLosslessJpeg(file)
                    DngParser.COMPRESSION_JPEG_XL -> decodeCfaJpegXl(file)
                    else -> throw DngFormatException(
                        "Unsupported DNG compression ${meta.compression} for CFA data"
                    )
                }
                if (full != null) {
                    val row = SampleRow(meta.width, full)
                    for (v in cfa) row.add(v.toInt())
                }
                demosaicCfaBlock(meta, cfa, step, outW, outH)
            }
            else -> throw DngFormatException(
                "Unsupported DNG PhotometricInterpretation ${meta.photometricInterpretation}; " +
                    "expected LinearRaw (34892) or CFA (32803)"
            )
        }

        val decodeTimeMs = (System.nanoTime() - startNanos) / 1_000_000L
        return DngLinearImage(
            width = outW,
            height = outH,
            rgb = rgb,
            metadata = meta,
            decodeTimeMs = decodeTimeMs,
            sensorStep = step
        )
    }

    // Cache unsigned samples in little-endian order, with one write per sensor row.
    private class SampleRow(samples: Int, val output: OutputStream) {
        private val bytes = ByteArray(samples * 2)
        private var index = 0
        fun add(value: Int) {
            bytes[index++] = value.toByte()
            bytes[index++] = (value ushr 8).toByte()
            if (index == bytes.size) {
                output.write(bytes)
                index = 0
            }
        }
    }

    // --- LinearRaw ------------------------------------------------------------------------------

    private fun decodeLinearLosslessJpeg(
        file: DngFile, step: Int, outW: Int, outH: Int, full: OutputStream?
    ): FloatArray {
        val meta = file.metadata
        val out = FloatArray(outW * outH * 3)
        val black = IntArray(3) { meta.blackLevel.getOrElse(it) { meta.blackLevel[0] } }
        val white = IntArray(3) { meta.whiteLevel.getOrElse(it) { meta.whiteLevel[0] } }
        val row = full?.let { SampleRow(meta.width * 3, it) }
        val invRange = FloatArray(3) { c ->
            1f / (white[c] - black[c]).toFloat()
        }
        val expectedStrips = (meta.height + meta.rowsPerStrip - 1) / meta.rowsPerStrip
        for (s in 0 until expectedStrips) {
            val rowOffset = s * meta.rowsPerStrip
            val rowsInStrip = minOf(meta.rowsPerStrip, meta.height - rowOffset)
            val offset = file.stripOffset(s)
            val length = file.stripByteCount(s)
            val info = LosslessJpegDecoder.decode(
                data = file.data,
                offset = offset,
                length = length,
                rowOffset = rowOffset,
                sampleStride = if (row == null) step else 1
            ) { x, y, samples, count ->
                if (count != 3) {
                    throw DngFormatException("LinearRaw lossless JPEG must have 3 components (got $count)")
                }
                if (row != null) {
                    for (c in 0..2) row.add(samples[c])
                    if (x % step != 0 || y % step != 0) return@decode
                }
                val ox = x / step
                val oy = y / step
                if (ox in 0 until outW && oy in 0 until outH) {
                    val dest = (oy * outW + ox) * 3
                    for (c in 0 until 3) {
                        val v = (samples[c] - black[c]) * invRange[c]
                        out[dest + c] = v.coerceIn(0f, 1f)
                    }
                }
            }
            if (info.width != meta.width || info.components != 3) {
                throw DngFormatException(
                    "LinearRaw lossless JPEG layout mismatch: expected ${meta.width}×… with 3 components, " +
                        "got ${info.width}×${info.height} with ${info.components}"
                )
            }
            if (info.height != rowsInStrip) {
                throw DngFormatException(
                    "LinearRaw lossless JPEG strip $s has height ${info.height}, expected $rowsInStrip"
                )
            }
            if (info.precision != meta.bitDepth) {
                throw DngFormatException(
                    "LinearRaw lossless JPEG precision ${info.precision} does not match BitsPerSample ${meta.bitDepth}"
                )
            }
        }
        return out
    }

    private fun decodeLinearUncompressed(
        file: DngFile, step: Int, outW: Int, outH: Int, full: OutputStream?
    ): FloatArray {
        val meta = file.metadata
        val out = FloatArray(outW * outH * 3)
        val black = IntArray(3) { meta.blackLevel.getOrElse(it) { meta.blackLevel[0] } }
        val white = IntArray(3) { meta.whiteLevel.getOrElse(it) { meta.whiteLevel[0] } }
        val invRange = FloatArray(3) { c -> 1f / (white[c] - black[c]).toFloat() }
        val rows = UncompressedRows(file)
        val cacheRow = full?.let { SampleRow(meta.width * 3, it) }
        val stride = if (cacheRow == null) step else 1
        for (y in 0 until meta.height step stride) {
            val base = rows.rowBase(y)
            for (x in 0 until meta.width step stride) {
                val dest = ((y / step) * outW + x / step) * 3
                val keep = y % step == 0 && x % step == 0
                for (c in 0..2) {
                    val raw = rows.readSample(base, x * 3 + c)
                    cacheRow?.add(raw)
                    if (keep) out[dest + c] = ((raw - black[c]) * invRange[c]).coerceIn(0f, 1f)
                }
            }
        }
        return out
    }

    // --- JPEG XL (DNG 1.7, compression 52546; Samsung Expert RAW) --------------------------------

    private fun checkJxlPixelLimit(meta: DngMetadata) {
        val pixels = meta.width.toLong() * meta.height.toLong()
        if (pixels > MAX_JXL_PIXELS) {
            throw DngFormatException(
                "This JPEG XL Expert RAW DNG is ${meta.width}×${meta.height} ($pixels pixels). " +
                    "This build decodes JPEG XL up to $MAX_JXL_PIXELS pixels " +
                    "(${MAX_JXL_PIXELS / 1_000_000} MP), which covers the 12 MP and 50 MP Expert RAW modes. " +
                    "200 MP Expert RAW JXL files are not supported yet; use 12/50 MP Expert RAW or Pro mode RAW/DNG."
            )
        }
    }

    private fun requireJxlDecodeSupport(meta: DngMetadata) {
        if (!JxlNative.isAvailable) {
            throw DngFormatException(
                "${DngParser.JPEG_XL_UNAVAILABLE_MESSAGE} ${JxlNative.unavailableMessage}"
            )
        }
        if (meta.samplesPerPixel !in 1..MAX_JXL_CHANNELS) {
            throw DngFormatException(
                "Unsupported JPEG XL DNG: SamplesPerPixel ${meta.samplesPerPixel} is not supported."
            )
        }
        checkJxlPixelLimit(meta)
    }

    /**
     * Decode a LinearRaw JPEG XL DNG into the cached proxy. Each strip is one JXL codestream
     * (bare or container). Rust/jxl-oxide decodes the frame and subsamples every [step]-th
     * pixel on the way out, so only the proxy shorts cross JNI.
     */
    private fun decodeLinearJpegXl(
        file: DngFile, step: Int, outW: Int, outH: Int, full: OutputStream?
    ): FloatArray {
        val meta = file.metadata
        requireJxlDecodeSupport(meta)
        if (meta.samplesPerPixel != 3) {
            throw DngFormatException("Unsupported LinearRaw JPEG XL DNG: SamplesPerPixel must be 3")
        }
        val out = FloatArray(outW * outH * 3)
        val black = IntArray(3) { meta.blackLevel.getOrElse(it) { meta.blackLevel[0] } }
        val white = IntArray(3) { meta.whiteLevel.getOrElse(it) { meta.whiteLevel[0] } }
        val invRange = FloatArray(3) { c -> 1f / (white[c] - black[c]).toFloat() }
        val expectedStrips = (meta.height + meta.rowsPerStrip - 1) / meta.rowsPerStrip
        val sampledCols = (meta.width + step - 1) / step
        if (sampledCols != outW) {
            throw DngFormatException("Internal error: JPEG XL proxy width mismatch")
        }
        for (s in 0 until expectedStrips) {
            val rowOffset = s * meta.rowsPerStrip
            val rowsInStrip = minOf(meta.rowsPerStrip, meta.height - rowOffset)
            val offset = file.stripOffset(s)
            val length = file.stripByteCount(s)
            val phase = (step - (rowOffset % step)) % step
            val samples = JxlNative.decode(
                data = file.data,
                offset = offset,
                length = length,
                width = meta.width,
                height = rowsInStrip,
                channels = 3,
                bits = meta.bitDepth,
                step = step,
                rowPhase = phase,
                output = full
            )
            val sampledRows = if (rowsInStrip > phase) (rowsInStrip - 1 - phase) / step + 1 else 0
            if (samples.size.toLong() != sampledCols.toLong() * sampledRows * 3L) {
                throw DngFormatException(
                    "JPEG XL decoder returned ${samples.size} samples for strip $s; expected " +
                        "${sampledCols * sampledRows * 3}"
                )
            }
            val oyStart = (rowOffset + phase) / step
            for (r in 0 until sampledRows) {
                val oy = oyStart + r
                if (oy >= outH) continue
                for (ox in 0 until sampledCols) {
                    val si = (r * sampledCols + ox) * 3
                    val dest = (oy * outW + ox) * 3
                    for (c in 0 until 3) {
                        val raw = samples[si + c].toInt() and 0xFFFF
                        val v = ((raw - black[c]) * invRange[c]).coerceIn(0f, 1f)
                        out[dest + c] = v
                    }
                }
            }
        }
        return out
    }

    /** Decode a CFA JPEG XL DNG at full resolution, then reuse the 2×2 block demosaic. */
    private fun decodeCfaJpegXl(file: DngFile): ShortArray {
        val meta = file.metadata
        requireJxlDecodeSupport(meta)
        if (meta.samplesPerPixel != 1) {
            throw DngFormatException("Unsupported CFA JPEG XL DNG: SamplesPerPixel must be 1")
        }
        val cfa = ShortArray(meta.width * meta.height)
        val expectedStrips = (meta.height + meta.rowsPerStrip - 1) / meta.rowsPerStrip
        for (s in 0 until expectedStrips) {
            val rowOffset = s * meta.rowsPerStrip
            val rowsInStrip = minOf(meta.rowsPerStrip, meta.height - rowOffset)
            val samples = JxlNative.decode(
                data = file.data,
                offset = file.stripOffset(s),
                length = file.stripByteCount(s),
                width = meta.width,
                height = rowsInStrip,
                channels = 1,
                bits = meta.bitDepth,
                step = 1,
                rowPhase = 0
            )
            if (samples.size != meta.width * rowsInStrip) {
                throw DngFormatException(
                    "JPEG XL decoder returned ${samples.size} samples for CFA strip $s; " +
                        "expected ${meta.width * rowsInStrip}"
                )
            }
            samples.copyInto(cfa, destinationOffset = rowOffset * meta.width)
        }
        return cfa
    }

    // --- CFA ------------------------------------------------------------------------------------

    private fun decodeCfaLosslessJpeg(file: DngFile): ShortArray {
        val meta = file.metadata
        val cfa = ShortArray(meta.width * meta.height)
        val expectedStrips = (meta.height + meta.rowsPerStrip - 1) / meta.rowsPerStrip
        for (s in 0 until expectedStrips) {
            val rowOffset = s * meta.rowsPerStrip
            val rowsInStrip = minOf(meta.rowsPerStrip, meta.height - rowOffset)
            val offset = file.stripOffset(s)
            val length = file.stripByteCount(s)
            val info = LosslessJpegDecoder.decode(
                data = file.data,
                offset = offset,
                length = length,
                rowOffset = rowOffset,
                sampleStride = 1
            ) { x, y, samples, count ->
                if (count != 1) {
                    throw DngFormatException("CFA lossless JPEG must have 1 component (got $count)")
                }
                if (x in 0 until meta.width && y in 0 until meta.height) {
                    cfa[y * meta.width + x] = samples[0].toShort()
                }
            }
            if (info.width != meta.width || info.components != 1) {
                throw DngFormatException(
                    "CFA lossless JPEG layout mismatch: expected ${meta.width}×… with 1 component, " +
                        "got ${info.width}×${info.height} with ${info.components}"
                )
            }
            if (info.height != rowsInStrip) {
                throw DngFormatException(
                    "CFA lossless JPEG strip $s has height ${info.height}, expected $rowsInStrip"
                )
            }
        }
        return cfa
    }

    private fun decodeCfaUncompressed(file: DngFile): ShortArray {
        val meta = file.metadata
        val cfa = ShortArray(meta.width * meta.height)
        val rows = UncompressedRows(file)
        val width = meta.width
        val height = meta.height
        for (y in 0 until height) {
            val rowBase = rows.rowBase(y)
            val destRow = y * width
            for (x in 0 until width) {
                val v = rows.readSample(rowBase, x)
                cfa[destRow + x] = v.toShort()
            }
        }
        return cfa
    }

    internal fun demosaicCfaBlock(
        meta: DngMetadata,
        cfa: ShortArray,
        step: Int,
        outW: Int,
        outH: Int
    ): FloatArray {
        val pattern = meta.cfaPatternBytes
            ?: throw DngFormatException("Invalid CFA DNG: missing CFAPattern")
        // Map CFA pattern bytes (0=R, 1=G, 2=B, 3=G) to compact's RGB index (0,1,2).
        val siteColor = IntArray(4) { i ->
            when (pattern[i]) {
                0 -> 0
                1, 3 -> 1
                2 -> 2
                else -> throw DngFormatException("Invalid CFA pattern value ${pattern[i]}")
            }
        }
        val black = IntArray(3) { c ->
            meta.blackLevel.getOrElse(c) { meta.blackLevel.getOrElse(0) { 0 } }
        }
        val white = IntArray(3) { c ->
            meta.whiteLevel.getOrElse(c) { meta.whiteLevel.getOrElse(0) { 1 } }
        }
        val invRange = FloatArray(3) { c -> 1f / (white[c] - black[c]).toFloat() }
        val width = meta.width
        val height = meta.height
        val out = FloatArray(outW * outH * 3)
        // At native size retain the measured channel at its own site. Estimate
        // green along the lower-gradient axis, and the opposite colour diagonally.
        // This is an interpolation model, not Sony's undisclosed CCD implementation.
        if (step == 1 && width >= 2 && height >= 2) {
            val floor = IntArray(4) { site ->
                if (meta.blackLevelRaw.size == 4) meta.blackLevelRaw[site] else black[siteColor[site]]
            }
            val gain = FloatArray(4) { site ->
                val ceiling = if (meta.whiteLevelRaw.size == 4) meta.whiteLevelRaw[site] else white[siteColor[site]]
                1f / (ceiling - floor[site]).coerceAtLeast(1)
            }
            fun sample(x: Int, y: Int): Float {
                val s = (y and 1) * 2 + (x and 1)
                return (((cfa[y*width+x].toInt() and 65535) - floor[s]) * gain[s]).coerceIn(0f, 1f)
            }
            for (y in 0 until outH) {
                val up = if (y == 0) 1 else y - 1
                val down = if (y == height - 1) y - 1 else y + 1
                for (x in 0 until outW) {
                    val left = if (x == 0) 1 else x - 1
                    val right = if (x == width - 1) x - 1 else x + 1
                    val s = (y and 1) * 2 + (x and 1)
                    val c = siteColor[s]
                    val i = (y * width + x) * 3
                    out[i+c] = sample(x, y)
                    val a = sample(left, y)
                    val b = sample(right, y)
                    val u = sample(x, up)
                    val v = sample(x, down)
                    if (c == 1) {
                        out[i+siteColor[s xor 1]] = (a+b)*0.5f
                        out[i+siteColor[s xor 2]] = (u+v)*0.5f
                    } else {
                        val dx = kotlin.math.abs(a-b) + 0.001f
                        val dy = kotlin.math.abs(u-v) + 0.001f
                        out[i+1] = ((a+b)*dy + (u+v)*dx) / (2f*(dx+dy))
                        out[i+2-c] = (sample(left, up) + sample(right, up) +
                            sample(left, down) + sample(right, down)) * 0.25f
                    }
                }
            }
            return out
        }
        val sums = FloatArray(3)
        val counts = IntArray(3)

        for (oy in 0 until outH) {
            val y0 = oy * step
            for (ox in 0 until outW) {
                val x0 = ox * step
                sums.fill(0f)
                counts.fill(0)
                for (dy in 0..1) {
                    val cy = y0 + dy
                    if (cy >= height && y0 >= height) continue
                    val sy = if (cy < height) cy else height - 1
                    for (dx in 0..1) {
                        val cx = x0 + dx
                        if (cx >= width && x0 >= width) continue
                        val sx = if (cx < width) cx else width - 1
                        val color = siteColor[(cy and 1) * 2 + (cx and 1)]
                        val raw = cfa[sy * width + sx].toInt() and 0xFFFF
                        // Site raw levels can be per-CFA-pattern values when BlackLevel has 4 entries.
                        val rawBlack: Int
                        val rawWhite: Int
                        if (meta.blackLevelRaw.size >= 4 && meta.whiteLevelRaw.size >= 4) {
                            val siteIndex = (cy and 1) * 2 + (cx and 1)
                            rawBlack = meta.blackLevelRaw[siteIndex]
                            rawWhite = meta.whiteLevelRaw[siteIndex]
                        } else {
                            rawBlack = black[color]
                            rawWhite = white[color]
                        }
                        val norm = ((raw - rawBlack).toFloat() / (rawWhite - rawBlack).toFloat()).coerceIn(0f, 1f)
                        sums[color] += norm
                        counts[color]++
                    }
                }
                val dest = (oy * outW + ox) * 3
                for (c in 0 until 3) {
                    // RGGB/GRBG/GBRG/BGGR each have 1 R, 2 G, 1 B site per 2×2 block.
                    if (counts[c] > 0) {
                        out[dest + c] = (sums[c] / counts[c]).coerceIn(0f, 1f)
                    } else {
                        // Odd-sized edge fallback: use the nearest available normalised sample.
                        out[dest + c] = 0f
                    }
                }
            }
        }
        return out
    }

    // --- Raw uncompressed sample reader ---------------------------------------------------------

    private class UncompressedRows(private val file: DngFile) {
        private val meta = file.metadata
        private val data = file.data
        private val bits = meta.bitDepth
        private val spp = meta.samplesPerPixel
        private val bytesPerRowLong = (meta.width.toLong() * spp.toLong() * bits.toLong() + 7L) / 8L
        private val bytesPerRow = bytesPerRowLong.toInt()

        fun rowBase(y: Int): Int {
            val strip = y / meta.rowsPerStrip
            if (strip !in meta.stripOffsets.indices) {
                throw DngFormatException("Truncated DNG file: raw row $y is outside the available strips")
            }
            val localRow = y - strip * meta.rowsPerStrip
            val base = meta.stripOffsets[strip].toLong() + localRow.toLong() * bytesPerRowLong
            val stripEnd = meta.stripOffsets[strip].toLong() + meta.stripByteCounts[strip].toLong()
            if (localRow < 0 || base < meta.stripOffsets[strip].toLong() ||
                base + bytesPerRowLong > stripEnd
            ) {
                throw DngFormatException("Truncated DNG file: raw row $y lies outside its strip")
            }
            if (base < 0L || base > Int.MAX_VALUE.toLong()) {
                throw DngFormatException("Truncated DNG file: raw row $y offset overflow")
            }
            return base.toInt()
        }

        fun readSample(rowBase: Int, sampleIndex: Int): Int {
            return when (bits) {
                8 -> {
                    val idx = rowBase + sampleIndex
                    if (idx < 0 || idx >= data.size) {
                        throw DngFormatException("Truncated DNG file: raw sample outside file")
                    }
                    data[idx].toInt() and 0xFF
                }
                16 -> {
                    val idx = rowBase + sampleIndex * 2
                    if (idx < 0 || idx + 2 > data.size) {
                        throw DngFormatException("Truncated DNG file: 16-bit raw sample outside file")
                    }
                    val b0 = data[idx].toInt() and 0xFF
                    val b1 = data[idx + 1].toInt() and 0xFF
                    if (meta.littleEndian) (b0 or (b1 shl 8)) else ((b0 shl 8) or b1)
                }
                else -> {
                    val bitPos = sampleIndex.toLong() * bits.toLong()
                    val bytePosLong = rowBase.toLong() + (bitPos ushr 3)
                    val shift = (bitPos and 7L).toInt()
                    val bytesNeeded = (shift + bits + 7) ushr 3
                    if (bytePosLong < 0L || bytePosLong + bytesNeeded > data.size.toLong()) {
                        throw DngFormatException("Truncated DNG file: packed raw sample outside file")
                    }
                    val bp = bytePosLong.toInt()
                    var acc = 0
                    for (i in 0 until bytesNeeded) {
                        acc = (acc shl 8) or (data[bp + i].toInt() and 0xFF)
                    }
                    val totalBits = bytesNeeded * 8
                    (acc ushr (totalBits - shift - bits)) and ((1 shl bits) - 1)
                }
            }
        }
    }
}
