package com.mamimi.app.dng

/**
 * Thrown for every malformed, truncated or unsupported DNG/RAW input. Messages are user-facing and
 * surfaced verbatim by the ViewModel, so arbitrary bytes can never crash the app with an untyped
 * exception.
 */
class DngFormatException(message: String) : Exception(message)

/**
 * Parsed DNG metadata and raw-image container facts. Matrices are 3×3 row-major FloatArrays (9
 * entries); AsShotNeutral is [R, G, B]. Black/white levels are normalised to one value per sample
 * channel; the raw tag arrays are kept for reference.
 */
data class DngMetadata(
    val make: String,
    val model: String,
    val width: Int,
    val height: Int,
    val bitsPerSample: IntArray,
    val compression: Int,
    val photometricInterpretation: Int,
    val samplesPerPixel: Int,
    val orientation: Int,
    val cfaRepeatPatternDim: IntArray?,
    val cfaPatternBytes: IntArray?,
    val cfaPattern: String?,
    val dngVersion: IntArray,
    val blackLevel: IntArray,
    val whiteLevel: IntArray,
    val blackLevelRaw: IntArray,
    val whiteLevelRaw: IntArray,
    val defaultCropOrigin: IntArray?,
    val defaultCropSize: IntArray?,
    val activeArea: IntArray?,
    val colorMatrix1: FloatArray?,
    val colorMatrix2: FloatArray?,
    val forwardMatrix1: FloatArray?,
    val forwardMatrix2: FloatArray?,
    val asShotNeutral: FloatArray?,
    val calibrationIlluminant1: Int?,
    val calibrationIlluminant2: Int?,
    val stripOffsets: IntArray,
    val stripByteCounts: IntArray,
    val rowsPerStrip: Int,
    val rawIfdOffset: Int,
    val littleEndian: Boolean,
    val iso: Int? = null,
    val flashFired: Boolean = false,
    val noiseSeed: Int = 0,
    val baselineExposure: Double = 0.0,
    val focalLengthMm: Double? = null,
    val cameraCalibration1: FloatArray? = null,
    val cameraCalibration2: FloatArray? = null,
    val analogBalance: FloatArray? = null
) {
    // The current calibration covers only the 12 MP main-camera lossless pipeline.
    val supportsS26Meter: Boolean get() = model.equals("Galaxy S26 Ultra", true) &&
        isLinearRaw && width == 4000 && height == 3000 && bitDepth == 12 &&
        compression == 7 && focalLengthMm?.let { it in 6.45..6.55 } == true &&
        baselineExposure == 0.0 && !flashFired

    val bitDepth: Int get() = bitsPerSample.maxOrNull() ?: 0
    val bits: Int get() = bitDepth
    val isLinearRaw: Boolean get() = photometricInterpretation == DngParser.PHOTOMETRIC_LINEAR_RAW
    val isCfa: Boolean get() = photometricInterpretation == DngParser.PHOTOMETRIC_CFA

    val dngVersionString: String
        get() = if (dngVersion.size >= 2) {
            "${dngVersion[0]}.${dngVersion[1]}"
        } else {
            dngVersion.joinToString(".")
        }

    /** e.g. `Galaxy S23 Ultra · 3648×2736 · 12-BIT · LINEAR DNG`. */
    fun metadataSummary(): String {
        val kind = if (isLinearRaw) "LINEAR DNG" else "CFA DNG"
        return "$model · ${width}×${height} · $bitDepth-BIT · $kind"
    }

    /** Second metadata line, includes compression and linear/CFA distinction. */
    fun rawSummary(): String {
        val compressionName = when (compression) {
            DngParser.COMPRESSION_UNCOMPRESSED -> "UNCOMPRESSED"
            DngParser.COMPRESSION_LOSSLESS_JPEG -> "LOSSLESS JPEG"
            DngParser.COMPRESSION_JPEG_XL -> "JPEG XL"
            DngParser.COMPRESSION_LOSSY_JPEG -> "LOSSY JPEG"
            else -> "COMPRESSION $compression"
        }
        val kind = if (isCfa) "CFA ${cfaPattern ?: "?"}" else "LINEAR RAW"
        return "${width}×${height} RAW · $bitDepth-BIT · $compressionName · $kind"
    }
}

/**
 * Parsed DNG file. Holds the source bytes plus strip offsets/lengths rather than copying the raw
 * strip; [DngDecoder] reads directly from [data]. The ViewModel drops the DngFile after decoding so
 * only the decoded linear cache stays in memory.
 */
class DngFile(
    val metadata: DngMetadata,
    val data: ByteArray
) {
    val width: Int get() = metadata.width
    val height: Int get() = metadata.height
    val stripOffsets: IntArray get() = metadata.stripOffsets
    val stripByteCounts: IntArray get() = metadata.stripByteCounts
    val rowsPerStrip: Int get() = metadata.rowsPerStrip

    fun stripOffset(index: Int): Int = metadata.stripOffsets[index]
    fun stripByteCount(index: Int): Int = metadata.stripByteCounts[index]
}
