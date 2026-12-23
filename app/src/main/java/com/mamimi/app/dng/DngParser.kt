package com.mamimi.app.dng

import kotlin.math.roundToInt

/**
 * Pure Kotlin parser for DNG (TIFF/IFD) containers. Supports stripped raw images only, with the raw
 * image either in IFD0 or in a SubIFD, and validates every offset/count against the file so
 * arbitrary bytes produce a typed [DngFormatException] instead of a crash.
 */
object DngParser {

    const val PHOTOMETRIC_CFA = 32803
    const val PHOTOMETRIC_LINEAR_RAW = 34892
    const val COMPRESSION_UNCOMPRESSED = 1
    const val COMPRESSION_LOSSY_JPEG = 6
    const val COMPRESSION_LOSSLESS_JPEG = 7
    const val COMPRESSION_DEFLATE = 8
    const val COMPRESSION_JPEG_XL = 52546

    const val JPEG_XL_UNAVAILABLE_MESSAGE =
        "JPEG XL DNG (compression 52546) was recognized, but the native JPEG XL decoder is " +
            "not available in this build (libmamimi_jxl missing for this device ABI)."
    const val DEFLATE_MESSAGE =
        "Deflate-compressed DNG (compression 8) is not supported. Use an uncompressed, " +
            "lossless-JPEG or JPEG XL DNG."
    const val LOSSY_JPEG_MESSAGE =
        "Lossy JPEG DNG (compression 6) is not supported. Only uncompressed, lossless-JPEG " +
            "(SOF3) and JPEG XL (52546) DNGs are decoded."
    const val TILES_MESSAGE =
        "Tiled DNG images are not supported. Only strip-based DNG files are decoded."
    const val UNSUPPORTED_CFA_SIZE_MESSAGE =
        "Unsupported CFA pattern size. Only 2×2 Bayer CFA DNGs are supported."

    private const val TAG_WIDTH = 0x0100
    private const val TAG_HEIGHT = 0x0101
    private const val TAG_BITS = 0x0102
    private const val TAG_COMPRESSION = 0x0103
    private const val TAG_PHOTOMETRIC = 0x0106
    private const val TAG_MAKE = 0x010f
    private const val TAG_MODEL = 0x0110
    private const val TAG_STRIP_OFFSETS = 0x0111
    private const val TAG_ORIENTATION = 0x0112
    private const val TAG_SAMPLES_PER_PIXEL = 0x0115
    private const val TAG_ROWS_PER_STRIP = 0x0116
    private const val TAG_STRIP_BYTE_COUNTS = 0x0117
    private const val TAG_PLANAR_CONFIGURATION = 0x011c
    private const val TAG_TILE_WIDTH = 0x0142
    private const val TAG_TILE_LENGTH = 0x0143
    private const val TAG_TILE_OFFSETS = 0x0144
    private const val TAG_TILE_BYTE_COUNTS = 0x0145
    private const val TAG_SUB_IFDS = 0x014a

    private const val TAG_CFA_REPEAT_PATTERN_DIM = 0x828d
    private const val TAG_CFA_PATTERN = 0x828e

    private const val TAG_DNG_VERSION = 0xc612
    private const val TAG_UNIQUE_CAMERA_MODEL = 0xc614
    private const val TAG_BLACK_LEVEL = 0xc61a
    private const val TAG_WHITE_LEVEL = 0xc61d
    private const val TAG_DEFAULT_CROP_ORIGIN = 0xc61f
    private const val TAG_DEFAULT_CROP_SIZE = 0xc620
    private const val TAG_COLOR_MATRIX1 = 0xc621
    private const val TAG_COLOR_MATRIX2 = 0xc622
    private const val TAG_AS_SHOT_NEUTRAL = 0xc628
    private const val TAG_CALIBRATION_ILLUMINANT1 = 0xc65a
    private const val TAG_CALIBRATION_ILLUMINANT2 = 0xc65b
    private const val TAG_ACTIVE_AREA = 0xc68d
    private const val TAG_FORWARD_MATRIX1 = 0xc714
    private const val TAG_FORWARD_MATRIX2 = 0xc715

    private val TILE_TAGS = intArrayOf(TAG_TILE_WIDTH, TAG_TILE_LENGTH, TAG_TILE_OFFSETS, TAG_TILE_BYTE_COUNTS)

    private const val MAX_IFD_ENTRIES = 4096
    private const val MAX_SUB_IFDS = 32
    private const val MAX_STRIPS = 8192
    private const val MAX_TAG_BYTES = 64L * 1024L * 1024L
    private const val MAX_DIMENSION = 100_000
    private const val MAX_PIXELS = 250_000_000L

    // TIFF field type sizes: 1 BYTE, 2 ASCII, 3 SHORT, 4 LONG, 5 RATIONAL,
    // 6 SBYTE, 7 UNDEFINED, 8 SSHORT, 9 SLONG, 10 SRATIONAL, 11 FLOAT, 12 DOUBLE, 13 IFD.
    private fun typeSize(type: Int): Int = when (type) {
        1, 2, 6, 7 -> 1
        3, 8 -> 2
        4, 9, 11, 13 -> 4
        5, 10, 12 -> 8
        else -> 0
    }

    private data class TiffEntry(
        val tag: Int,
        val type: Int,
        val count: Int,
        val dataOffset: Int,
        val dataSize: Int
    )

    private data class IfdResult(
        val offset: Int,
        val entryCount: Int,
        val entries: List<TiffEntry>
    ) {
        fun find(tag: Int): TiffEntry? = entries.firstOrNull { it.tag == tag }
        fun has(tag: Int): Boolean = entries.any { it.tag == tag }
    }

    fun parse(bytes: ByteArray): DngFile {
        try {
            return parseInternal(bytes)
        } catch (e: DngFormatException) {
            throw e
        } catch (e: Exception) {
            throw DngFormatException("Invalid or truncated DNG file: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun parseInternal(data: ByteArray): DngFile {
        if (data.size < 8) {
            throw DngFormatException("Invalid DNG file: too short to be a TIFF container")
        }
        val littleEndian = when {
            data[0] == 'I'.code.toByte() && data[1] == 'I'.code.toByte() -> true
            data[0] == 'M'.code.toByte() && data[1] == 'M'.code.toByte() -> false
            else -> throw DngFormatException("Invalid DNG file: byte order must be 'II' or 'MM'")
        }
        if (u16(data, 2, littleEndian) != 42) {
            throw DngFormatException("Invalid DNG file: bad TIFF magic number")
        }
        val ifd0OffsetLong = u32(data, 4, littleEndian)
        val ifd0Offset = checkedOffset(ifd0OffsetLong, data.size, "IFD0")
        val ifd0 = parseIfd(data, ifd0Offset, littleEndian, "IFD0")

        val subIfdOffsets = ifd0.find(TAG_SUB_IFDS)?.let { readUnsignedIntegers(data, it, littleEndian) } ?: LongArray(0)
        if (subIfdOffsets.size > MAX_SUB_IFDS) {
            throw DngFormatException("Invalid DNG file: implausible SubIFD count (${subIfdOffsets.size})")
        }
        val subIfds = ArrayList<IfdResult>(subIfdOffsets.size)
        for (rawOffset in subIfdOffsets) {
            if (rawOffset == 0L) continue
            val off = checkedOffset(rawOffset, data.size, "SubIFD")
            subIfds.add(parseIfd(data, off, littleEndian, "SubIFD"))
        }
        val allIfds = ArrayList<IfdResult>(subIfds.size + 1)
        allIfds.add(ifd0)
        allIfds.addAll(subIfds)

        // A DNG must carry DNGVersion somewhere in IFD0 / its SubIFDs.
        val dngVersionEntry = allIfds.firstNotNullOfOrNull { it.find(TAG_DNG_VERSION) }
            ?: throw DngFormatException("Invalid DNG file: missing DNGVersion tag (0xc612)")

        // Reject tiled DNGs up front (we only decode strips).
        for (ifd in allIfds) {
            if (TILE_TAGS.any { ifd.has(it) }) {
                throw DngFormatException(TILES_MESSAGE)
            }
        }

        // Choose the raw IFD: CFA or LinearRaw photometric interpretation with valid StripOffsets.
        val rawIfd = allIfds.firstOrNull { ifd ->
            val photo = readSingleInt(data, ifd.find(TAG_PHOTOMETRIC), littleEndian)?.toInt()
            val width = readSingleInt(data, ifd.find(TAG_WIDTH), littleEndian)
            val height = readSingleInt(data, ifd.find(TAG_HEIGHT), littleEndian)
            val stripEntry = ifd.find(TAG_STRIP_OFFSETS)
            val offsets = stripEntry?.let { readUnsignedIntegers(data, it, littleEndian) }
            (photo == PHOTOMETRIC_CFA || photo == PHOTOMETRIC_LINEAR_RAW) &&
                offsets != null && offsets.isNotEmpty() &&
                width != null && height != null && width > 0 && height > 0
        }

        if (rawIfd == null) {
            // Give unsupported-compression guidance even if no fully valid raw IFD was assembled.
            for (ifd in allIfds) {
                val c = readSingleInt(data, ifd.find(TAG_COMPRESSION), littleEndian)?.toInt()
                rejectUnsupportedCompression(c)
            }
            throw DngFormatException(
                "Invalid DNG file: no stripped CFA or LinearRaw raw image IFD was found"
            )
        }

        val compression = readSingleInt(data, rawIfd.find(TAG_COMPRESSION), littleEndian)?.toInt() ?: 1
        rejectUnsupportedCompression(compression)

        val photometric = readSingleInt(data, rawIfd.find(TAG_PHOTOMETRIC), littleEndian)?.toInt()
            ?: throw DngFormatException("Invalid DNG file: raw IFD missing PhotometricInterpretation")
        val widthLong = readSingleInt(data, rawIfd.find(TAG_WIDTH), littleEndian)
            ?: throw DngFormatException("Invalid DNG file: raw IFD missing ImageWidth")
        val heightLong = readSingleInt(data, rawIfd.find(TAG_HEIGHT), littleEndian)
            ?: throw DngFormatException("Invalid DNG file: raw IFD missing ImageLength")
        if (widthLong <= 0 || heightLong <= 0 || widthLong > MAX_DIMENSION || heightLong > MAX_DIMENSION) {
            throw DngFormatException("Invalid DNG file: implausible image size ${widthLong}×$heightLong")
        }
        val width = widthLong.toInt()
        val height = heightLong.toInt()
        if (width.toLong() * height.toLong() > MAX_PIXELS) {
            throw DngFormatException("Unsupported DNG size: ${width}×$height exceeds the pixel limit")
        }

        val sppLong = readSingleInt(data, rawIfd.find(TAG_SAMPLES_PER_PIXEL), littleEndian) ?: 1L
        if (sppLong < 1 || sppLong > 8) {
            throw DngFormatException("Invalid DNG file: implausible SamplesPerPixel ($sppLong)")
        }
        val spp = sppLong.toInt()

        val bitsRaw = rawIfd.find(TAG_BITS)?.let { readUnsignedIntegers(data, it, littleEndian) }
            ?: throw DngFormatException("Invalid DNG file: raw IFD missing BitsPerSample")
        if (bitsRaw.isEmpty()) throw DngFormatException("Invalid DNG file: empty BitsPerSample")
        val bitsList = bitsRaw.map { it.toInt() }
        if (bitsList.any { it !in 8..16 }) {
            throw DngFormatException(
                "Unsupported DNG bit depth ${bitsList.firstOrNull() ?: 0}; this build decodes 8–16 bit raw data."
            )
        }
        val bitDepth = bitsList.first()
        if (bitsList.any { it != bitDepth }) {
            throw DngFormatException("Unsupported DNG with mixed BitsPerSample values")
        }
        val bitsPerSample = IntArray(bitsList.size) { bitsList[it] }

        val orientation = (readSingleInt(data, rawIfd.find(TAG_ORIENTATION) ?: ifd0.find(TAG_ORIENTATION), littleEndian)?.toInt() ?: 1)
        if (orientation !in 1..8) {
            throw DngFormatException(
                "Unsupported DNG orientation $orientation; only 1–8 are supported."
            )
        }
        val planar = (readSingleInt(data, rawIfd.find(TAG_PLANAR_CONFIGURATION), littleEndian)?.toInt() ?: 1)
        if (planar != 1) {
            throw DngFormatException(
                "Unsupported DNG PlanarConfiguration $planar; only chunky/interleaved (1) is supported."
            )
        }

        var cfaRepeatDim: IntArray? = null
        var cfaBytes: IntArray? = null
        var cfaPattern: String? = null
        if (photometric == PHOTOMETRIC_LINEAR_RAW) {
            if (spp != 3) {
                throw DngFormatException(
                    "Unsupported LinearRaw DNG: SamplesPerPixel must be 3 (got $spp)."
                )
            }
        } else if (photometric == PHOTOMETRIC_CFA) {
            if (spp != 1) {
                throw DngFormatException(
                    "Unsupported CFA DNG: SamplesPerPixel must be 1 (got $spp)."
                )
            }
            val dimEntry = rawIfd.find(TAG_CFA_REPEAT_PATTERN_DIM) ?: ifd0.find(TAG_CFA_REPEAT_PATTERN_DIM)
            if (dimEntry != null) {
                val dim = readUnsignedIntegers(data, dimEntry, littleEndian)
                if (dim.size < 2 || dim[0] != 2L || dim[1] != 2L) {
                    throw DngFormatException(UNSUPPORTED_CFA_SIZE_MESSAGE)
                }
                cfaRepeatDim = intArrayOf(2, 2)
            } else {
                cfaRepeatDim = intArrayOf(2, 2)
            }
            val patternEntry = rawIfd.find(TAG_CFA_PATTERN) ?: ifd0.find(TAG_CFA_PATTERN)
                ?: throw DngFormatException("Invalid CFA DNG: missing CFAPattern (0x828e).")
            val bytes = readBytes(data, patternEntry)
            if (bytes.size != 4) {
                throw DngFormatException(UNSUPPORTED_CFA_SIZE_MESSAGE)
            }
            val chars = StringBuilder(4)
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                chars.append(
                    when (v) {
                        0 -> 'R'
                        1 -> 'G'
                        2 -> 'B'
                        3 -> 'G' // rawpy's RGBG naming maps 3 to G too
                        else -> throw DngFormatException("Invalid CFA DNG: unknown CFAPattern value $v")
                    }
                )
            }
            cfaBytes = IntArray(4) { bytes[it].toInt() and 0xFF }
            cfaPattern = chars.toString()
        }

        fun tagEntry(tag: Int): TiffEntry? = rawIfd.find(tag) ?: ifd0.find(tag)

        // Geometry / crop tags are informational for this build.
        val defaultCropOrigin = tagEntry(TAG_DEFAULT_CROP_ORIGIN)
            ?.let { readNumericArray(data, it, littleEndian) }
            ?.takeIf { it.size >= 2 }
            ?.let { intArrayOf(it[0].toInt(), it[1].toInt()) }
        val defaultCropSize = tagEntry(TAG_DEFAULT_CROP_SIZE)
            ?.let { readNumericArray(data, it, littleEndian) }
            ?.takeIf { it.size >= 2 }
            ?.let { intArrayOf(it[0].toInt(), it[1].toInt()) }
        val activeArea = tagEntry(TAG_ACTIVE_AREA)
            ?.let { readUnsignedIntegers(data, it, littleEndian) }
            ?.takeIf { it.size >= 4 }
            ?.let { intArrayOf(it[0].toInt(), it[1].toInt(), it[2].toInt(), it[3].toInt()) }

        val blackRawD = tagEntry(TAG_BLACK_LEVEL)?.let { readNumericArray(data, it, littleEndian) }
        val whiteRawD = tagEntry(TAG_WHITE_LEVEL)?.let { readNumericArray(data, it, littleEndian) }
        val blackRawInt = blackRawD?.let { d -> IntArray(d.size) { d[it].roundToInt() } } ?: IntArray(0)
        val whiteRawInt = whiteRawD?.let { d -> IntArray(d.size) { d[it].roundToInt() } } ?: IntArray(0)
        val blackLevel = normaliseLevels(blackRawD, spp, 0.0)
        val defaultWhite = (1L shl bitDepth) - 1L
        val whiteLevel = if (whiteRawD == null || whiteRawD.isEmpty()) {
            IntArray(spp) { if (defaultWhite > Int.MAX_VALUE) Int.MAX_VALUE else defaultWhite.toInt() }
        } else {
            normaliseLevels(whiteRawD, spp, defaultWhite.toDouble())
        }
        for (c in 0 until spp) {
            if (whiteLevel[c] <= blackLevel[c]) {
                throw DngFormatException(
                    "Invalid DNG file: white level (${whiteLevel[c]}) must exceed black level (${blackLevel[c]})"
                )
            }
        }

        // DNG camera and profile signatures both default to the empty string.
        val compatible = readAscii(data, tagEntry(50931)) == readAscii(data, tagEntry(50932))
        val colorMatrix1 = readMatrix(data, tagEntry(TAG_COLOR_MATRIX1), littleEndian)
        val colorMatrix2 = readMatrix(data, tagEntry(TAG_COLOR_MATRIX2), littleEndian)
        val forwardMatrix1 = readMatrix(data, tagEntry(TAG_FORWARD_MATRIX1), littleEndian)
        val forwardMatrix2 = readMatrix(data, tagEntry(TAG_FORWARD_MATRIX2), littleEndian)
        val asShotNeutral = readNeutral(data, tagEntry(TAG_AS_SHOT_NEUTRAL), littleEndian)
        val calibrationIlluminant1 = readSingleInt(data, tagEntry(TAG_CALIBRATION_ILLUMINANT1), littleEndian)?.toInt()
        val calibrationIlluminant2 = readSingleInt(data, tagEntry(TAG_CALIBRATION_ILLUMINANT2), littleEndian)?.toInt()

        val model = readAscii(data, tagEntry(TAG_UNIQUE_CAMERA_MODEL))
            .takeIf { it.isNotEmpty() }
            ?: readAscii(data, tagEntry(TAG_MODEL))
        val make = readAscii(data, tagEntry(TAG_MAKE))
        if (model.isEmpty()) {
            throw DngFormatException("Invalid DNG file: missing camera model (UniqueCameraModel/Model)")
        }

        val dngVersionBytes = readBytes(data, dngVersionEntry)
        if (dngVersionBytes.isEmpty()) {
            throw DngFormatException("Invalid DNG file: empty DNGVersion tag")
        }
        val dngVersion = IntArray(dngVersionBytes.size) { dngVersionBytes[it].toInt() and 0xFF }

        val stripOffsetsRaw = readUnsignedIntegers(data, rawIfd.find(TAG_STRIP_OFFSETS)!!, littleEndian)
        val stripCountsEntry = rawIfd.find(TAG_STRIP_BYTE_COUNTS)
            ?: throw DngFormatException("Invalid DNG file: raw IFD missing StripByteCounts (0x0117)")
        val stripCountsRaw = readUnsignedIntegers(data, stripCountsEntry, littleEndian)
        if (stripOffsetsRaw.isEmpty() || stripCountsRaw.isEmpty()) {
            throw DngFormatException("Invalid DNG file: empty StripOffsets/StripByteCounts")
        }
        if (stripOffsetsRaw.size != stripCountsRaw.size) {
            throw DngFormatException(
                "Invalid DNG file: StripOffsets (${stripOffsetsRaw.size}) and StripByteCounts " +
                    "(${stripCountsRaw.size}) counts differ"
            )
        }
        if (stripOffsetsRaw.size > MAX_STRIPS) {
            throw DngFormatException("Invalid DNG file: implausible strip count (${stripOffsetsRaw.size})")
        }
        val rowsPerStripRaw = readSingleInt(data, rawIfd.find(TAG_ROWS_PER_STRIP), littleEndian) ?: height.toLong()
        if (rowsPerStripRaw <= 0 || rowsPerStripRaw > Int.MAX_VALUE) {
            throw DngFormatException("Invalid DNG file: invalid RowsPerStrip ($rowsPerStripRaw)")
        }
        val rowsPerStrip = rowsPerStripRaw.toInt().coerceAtMost(height)

        val expectedStrips = (height + rowsPerStrip - 1) / rowsPerStrip
        if (stripOffsetsRaw.size < expectedStrips) {
            throw DngFormatException(
                "Truncated DNG file: ${stripOffsetsRaw.size} strips cannot cover $height rows " +
                    "at $rowsPerStrip rows per strip"
            )
        }
        val rowStride = ((width.toLong() * spp.toLong() * bitDepth.toLong()) + 7L) / 8L
        val stripOffsets = IntArray(stripOffsetsRaw.size)
        val stripByteCounts = IntArray(stripCountsRaw.size)
        for (s in stripOffsetsRaw.indices) {
            val off = stripOffsetsRaw[s]
            val cnt = stripCountsRaw[s]
            if (off > Int.MAX_VALUE || cnt > Int.MAX_VALUE || cnt <= 0L) {
                throw DngFormatException("Invalid DNG file: strip $s has an invalid offset/length")
            }
            val end = off + cnt
            if (off < 0L || end > data.size.toLong()) {
                throw DngFormatException("Truncated DNG file: raw strip $s extends past the end of the file")
            }
            if (compression == COMPRESSION_UNCOMPRESSED && s < expectedStrips) {
                val rowsInStrip = minOf(rowsPerStrip, height - s * rowsPerStrip)
                val required = rowsInStrip.toLong() * rowStride
                if (cnt < required) {
                    throw DngFormatException(
                        "Truncated DNG file: raw strip $s is smaller than the declared image data"
                    )
                }
            }
            stripOffsets[s] = off.toInt()
            stripByteCounts[s] = cnt.toInt()
        }

        // Optional EXIF sensitivity and flash state drive the scene-dependent stages.
        val exif = try {
            readSingleInt(data, ifd0.find(0x8769), littleEndian)?.takeIf { it in 1L until data.size.toLong() }
                ?.let { parseIfd(data, it.toInt(), littleEndian, "ExifIFD") }
        } catch (_: DngFormatException) { null }
        fun exifValue(tag: Int): Int? = try {
            readSingleInt(data, exif?.find(tag) ?: tagEntry(tag), littleEndian)?.toInt()
        } catch (_: DngFormatException) { null }

        val metadata = DngMetadata(
            baselineExposure = tagEntry(50730)?.let { readNumericArray(data, it, littleEndian) }
                ?.firstOrNull()?.takeIf { it.isFinite() } ?: 0.0,
            noiseSeed = com.mamimi.app.isp.CcdCapture.seed(data),
            cameraCalibration1 = if (compatible) readMatrix(data, tagEntry(50723), littleEndian) else null,
            cameraCalibration2 = if (compatible) readMatrix(data, tagEntry(50724), littleEndian) else null,
            analogBalance = readNeutral(data, tagEntry(50727), littleEndian),
            focalLengthMm = (exif?.find(37386) ?: tagEntry(37386))?.takeIf { it.count == 1 }
                ?.let { readNumericArray(data, it, littleEndian)?.firstOrNull() },
            iso = exifValue(0x8827)?.takeIf { it in 1..65534 },
            flashFired = exifValue(0x9209)?.and(1) == 1,
            make = make,
            model = model,
            width = width,
            height = height,
            bitsPerSample = bitsPerSample,
            compression = compression,
            photometricInterpretation = photometric,
            samplesPerPixel = spp,
            orientation = orientation,
            cfaRepeatPatternDim = cfaRepeatDim,
            cfaPatternBytes = cfaBytes,
            cfaPattern = cfaPattern,
            dngVersion = dngVersion,
            blackLevel = blackLevel,
            whiteLevel = whiteLevel,
            blackLevelRaw = blackRawInt,
            whiteLevelRaw = whiteRawInt,
            defaultCropOrigin = defaultCropOrigin,
            defaultCropSize = defaultCropSize,
            activeArea = activeArea,
            colorMatrix1 = colorMatrix1,
            colorMatrix2 = colorMatrix2,
            forwardMatrix1 = forwardMatrix1,
            forwardMatrix2 = forwardMatrix2,
            asShotNeutral = asShotNeutral,
            calibrationIlluminant1 = calibrationIlluminant1,
            calibrationIlluminant2 = calibrationIlluminant2,
            stripOffsets = stripOffsets,
            stripByteCounts = stripByteCounts,
            rowsPerStrip = rowsPerStrip,
            rawIfdOffset = rawIfd.offset,
            littleEndian = littleEndian
        )
        return DngFile(metadata, data)
    }

    private fun rejectUnsupportedCompression(compression: Int?) {
        when (compression) {
            COMPRESSION_DEFLATE -> throw DngFormatException(DEFLATE_MESSAGE)
            COMPRESSION_LOSSY_JPEG -> throw DngFormatException(LOSSY_JPEG_MESSAGE)
            null, COMPRESSION_UNCOMPRESSED, COMPRESSION_LOSSLESS_JPEG, COMPRESSION_JPEG_XL -> Unit
            else -> throw DngFormatException(
                "Unsupported DNG compression $compression; only uncompressed (1), lossless-JPEG (7) " +
                    "and JPEG XL (52546) are decoded."
            )
        }
    }

    private fun normaliseLevels(raw: DoubleArray?, spp: Int, default: Double): IntArray {
        if (raw == null || raw.isEmpty()) {
            val v = default.roundToInt()
            return IntArray(spp) { v }
        }
        if (raw.size == 1) {
            val v = raw[0].roundToInt()
            return IntArray(spp) { v }
        }
        return IntArray(spp) { c -> raw[c % raw.size].roundToInt() }
    }

    // --- TIFF parsing ---------------------------------------------------------------------------

    private fun parseIfd(data: ByteArray, ifdOffset: Int, littleEndian: Boolean, what: String): IfdResult {
        requireRange(data, ifdOffset.toLong(), 2L, "$what header")
        val entryCount = u16(data, ifdOffset, littleEndian)
        if (entryCount > MAX_IFD_ENTRIES) {
            throw DngFormatException("Invalid DNG file: implausible $what entry count ($entryCount)")
        }
        val entriesBytes = entryCount.toLong() * 12L
        requireRange(data, ifdOffset.toLong() + 2L, entriesBytes, "$what entries")
        val entries = ArrayList<TiffEntry>(entryCount)
        for (i in 0 until entryCount) {
            val entryOffsetLong = ifdOffset.toLong() + 2L + i.toLong() * 12L
            val entryOffset = entryOffsetLong.toInt()
            val tag = u16(data, entryOffset, littleEndian)
            val type = u16(data, entryOffset + 2, littleEndian)
            val countLong = u32(data, entryOffset + 4, littleEndian)
            val unit = typeSize(type)
            if (unit == 0) continue
            if (countLong < 0L || countLong > Int.MAX_VALUE.toLong()) {
                throw DngFormatException("Invalid DNG file: tag 0x${tag.toString(16)} count overflow")
            }
            val count = countLong.toInt()
            val totalLong = countLong * unit.toLong()
            if (totalLong > MAX_TAG_BYTES || totalLong > Int.MAX_VALUE.toLong()) {
                throw DngFormatException("Invalid DNG file: tag 0x${tag.toString(16)} size overflow")
            }
            val total = totalLong.toInt()
            val valueFieldOffset = entryOffset + 8
            val dataOffsetLong: Long
            if (total <= 4) {
                dataOffsetLong = valueFieldOffset.toLong()
            } else {
                val absolute = u32(data, valueFieldOffset, littleEndian)
                if (absolute < 0L || absolute > Int.MAX_VALUE.toLong() ||
                    absolute + totalLong > data.size.toLong()
                ) {
                    throw DngFormatException(
                        "Truncated DNG file: value of tag 0x${tag.toString(16)} lies outside the file"
                    )
                }
                dataOffsetLong = absolute
            }
            // Inline values are within the already validated IFD entry block.
            entries.add(TiffEntry(tag, type, count, dataOffsetLong.toInt(), total))
        }
        return IfdResult(ifdOffset, entryCount, entries)
    }

    private fun requireRange(data: ByteArray, offset: Long, length: Long, what: String) {
        if (offset < 0L || length < 0L || offset > data.size.toLong() - length) {
            throw DngFormatException("Truncated DNG file: $what")
        }
    }

    private fun checkedOffset(value: Long, fileSize: Int, what: String): Int {
        if (value < 0L || value > Int.MAX_VALUE.toLong() || value >= fileSize.toLong()) {
            throw DngFormatException("Invalid DNG file: $what offset outside file")
        }
        return value.toInt()
    }

    private fun u16(data: ByteArray, offset: Int, littleEndian: Boolean): Int {
        requireRange(data, offset.toLong(), 2L, "16-bit read")
        val b0 = data[offset].toInt() and 0xFF
        val b1 = data[offset + 1].toInt() and 0xFF
        return if (littleEndian) (b0 or (b1 shl 8)) else ((b0 shl 8) or b1)
    }

    private fun u32(data: ByteArray, offset: Int, littleEndian: Boolean): Long {
        requireRange(data, offset.toLong(), 4L, "32-bit read")
        val b0 = data[offset].toLong() and 0xFFL
        val b1 = data[offset + 1].toLong() and 0xFFL
        val b2 = data[offset + 2].toLong() and 0xFFL
        val b3 = data[offset + 3].toLong() and 0xFFL
        return if (littleEndian) {
            b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
        } else {
            (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
        }
    }

    private fun readSingleInt(data: ByteArray, entry: TiffEntry?, littleEndian: Boolean): Long? {
        if (entry == null) return null
        val values = readUnsignedIntegers(data, entry, littleEndian)
        return values.firstOrNull()
    }

    private fun readUnsignedIntegers(data: ByteArray, entry: TiffEntry, littleEndian: Boolean): LongArray {
        val count = entry.count
        if (count <= 0) return LongArray(0)
        return when (entry.type) {
            1, 7 -> LongArray(count) { i ->
                requireRange(data, (entry.dataOffset + i).toLong(), 1L, "BYTE array")
                data[entry.dataOffset + i].toLong() and 0xFFL
            }
            3 -> LongArray(count) { i ->
                val off = entry.dataOffset + i * 2
                requireRange(data, off.toLong(), 2L, "SHORT array")
                u16(data, off, littleEndian).toLong()
            }
            4, 13 -> LongArray(count) { i ->
                val off = entry.dataOffset + i * 4
                requireRange(data, off.toLong(), 4L, "LONG array")
                u32(data, off, littleEndian)
            }
            8 -> LongArray(count) { i ->
                val off = entry.dataOffset + i * 2
                requireRange(data, off.toLong(), 2L, "SSHORT array")
                u16(data, off, littleEndian).toShort().toLong()
            }
            9 -> LongArray(count) { i ->
                val off = entry.dataOffset + i * 4
                requireRange(data, off.toLong(), 4L, "SLONG array")
                u32(data, off, littleEndian).toInt().toLong()
            }
            else -> throw DngFormatException(
                "Invalid DNG file: tag 0x${entry.tag.toString(16)} has non-integer type ${entry.type}"
            )
        }
    }

    private fun readBytes(data: ByteArray, entry: TiffEntry): ByteArray {
        if (entry.dataSize <= 0) return ByteArray(0)
        requireRange(data, entry.dataOffset.toLong(), entry.dataSize.toLong(), "tag 0x${entry.tag.toString(16)} bytes")
        return data.copyOfRange(entry.dataOffset, entry.dataOffset + entry.dataSize)
    }

    private fun readAscii(data: ByteArray, entry: TiffEntry?): String {
        if (entry == null) return ""
        if (entry.type != 2 && entry.type != 1 && entry.type != 7) return ""
        if (entry.dataSize <= 0) return ""
        requireRange(data, entry.dataOffset.toLong(), entry.dataSize.toLong(), "ASCII tag")
        val raw = data.copyOfRange(entry.dataOffset, entry.dataOffset + entry.dataSize)
        var end = raw.indexOf(0.toByte())
        if (end < 0) end = raw.size
        return String(raw, 0, end, Charsets.ISO_8859_1).trim()
    }

    private fun readNumericArray(data: ByteArray, entry: TiffEntry, littleEndian: Boolean): DoubleArray? {
        val count = entry.count
        if (count <= 0) return null
        return when (entry.type) {
            1, 7 -> DoubleArray(count) { i -> (data[entry.dataOffset + i].toInt() and 0xFF).toDouble() }
            3 -> DoubleArray(count) { i -> u16(data, entry.dataOffset + i * 2, littleEndian).toDouble() }
            4, 13 -> DoubleArray(count) { i -> u32(data, entry.dataOffset + i * 4, littleEndian).toDouble() }
            5 -> {
                val out = DoubleArray(count)
                for (i in 0 until count) {
                    val off = entry.dataOffset + i * 8
                    val num = u32(data, off, littleEndian).toDouble()
                    val den = u32(data, off + 4, littleEndian).toDouble()
                    if (den == 0.0) return null
                    out[i] = num / den
                }
                out
            }
            10 -> {
                val out = DoubleArray(count)
                for (i in 0 until count) {
                    val off = entry.dataOffset + i * 8
                    val num = u32(data, off, littleEndian).toInt()
                    val den = u32(data, off + 4, littleEndian).toInt()
                    if (den == 0) return null
                    out[i] = num.toDouble() / den.toDouble()
                }
                out
            }
            else -> null
        }
    }

    private fun readMatrix(data: ByteArray, entry: TiffEntry?, littleEndian: Boolean): FloatArray? {
        if (entry == null) return null
        if (entry.type != 5 && entry.type != 10) return null
        if (entry.count != 9) return null
        val values = readNumericArray(data, entry, littleEndian) ?: return null
        return FloatArray(9) { values[it].toFloat() }
    }

    private fun readNeutral(data: ByteArray, entry: TiffEntry?, littleEndian: Boolean): FloatArray? {
        if (entry == null) return null
        if (entry.type != 5 && entry.type != 10) return null
        if (entry.count != 3) return null
        val values = readNumericArray(data, entry, littleEndian) ?: return null
        if (values.any { it <= 0.0 }) return null
        return FloatArray(3) { values[it].toFloat() }
    }
}
