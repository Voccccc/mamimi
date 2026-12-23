package com.mamimi.app.isp

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Thrown for every malformed, truncated or unsupported SR2 input. The app never lets arbitrary
 * bytes escape as an untyped exception.
 */
class Sr2FormatException(message: String) : Exception(message)

enum class WbPreset(val label: String) {
    AUTO("AUTO"),
    DAYLIGHT("DAY"),
    CLOUDY("CLOUD"),
    TUNGSTEN("TUNG"),
    FLASH("FLASH"),
    K4500("4500K"),
    FLUORESCENT("FLUOR")
}

enum class R1ColorMode(val label: String) {
    STANDARD("STD"),
    VIVID("VIVID"),
    REAL("REAL")
}

enum class PictureEffect(val label: String) { OFF("OFF"), MONO("B&W"), SEPIA("SEPIA") }

/** Contrast level 2 selects scene-adaptive gradation. */
data class IspSettings(
    val wb: WbPreset = WbPreset.AUTO,
    val colorMode: R1ColorMode = R1ColorMode.STANDARD,
    val sharpness: Int = 0,
    val contrast: Int = 0,
    val saturation: Int = 0,
    val effect: PictureEffect = PictureEffect.OFF,
    val sensor: CcdSensor = CcdSensor.OFF,
    val noise: CcdNoise = CcdNoise.AUTO,
    val mosaic: Boolean = false,
    val lens: Lens = Lens.OFF,
    val meter: Meter = Meter.ORIGINAL,
    val legacyColour: Boolean = false
)

/** Result of one full ISP pass. Pixels are opaque ARGB (0xFFRRGGBB). */
data class RenderResult(
    val width: Int,
    val height: Int,
    val pixels: IntArray,
    val meanLuma: Float,
    val renderTimeMs: Long,
    val exposureGain: Float = 1f,
    val gradation: Float = 0f
)

data class Rational(val numerator: Long, val denominator: Long)

data class ExifInfo(
    val exposureTime: Rational?,
    val fNumber: Rational?,
    val iso: Int?,
    val flashFired: Boolean = false,
    val creativeStyle: R1ColorMode? = null
) {
    fun hasAnyField(): Boolean = exposureTime != null || fNumber != null || iso != null

    fun formatExposure(): String? {
        val r = exposureTime ?: return null
        if (r.numerator <= 0L || r.denominator <= 0L) return null
        val seconds = r.numerator.toDouble() / r.denominator.toDouble()
        if (seconds >= 1.0) {
            val rounded = seconds.roundToLong().toDouble()
            val value = if (abs(seconds - rounded) < 0.05) rounded.toLong().toString()
            else String.format(Locale.US, "%.1f", seconds)
            return "${value}s"
        }
        val reciprocal = r.denominator.toDouble() / r.numerator.toDouble()
        val roundedInv = reciprocal.roundToLong()
        return if (abs(reciprocal - roundedInv.toDouble()) < 0.05) "1/${roundedInv}s"
        else String.format(Locale.US, "%.3fs", seconds)
    }

    fun formatFNumber(): String? {
        val r = fNumber ?: return null
        if (r.numerator <= 0L || r.denominator <= 0L) return null
        val value = r.numerator.toDouble() / r.denominator.toDouble()
        val rounded = value.roundToLong().toDouble()
        val text = if (abs(value - rounded) < 0.05) rounded.toLong().toString()
        else String.format(Locale.US, "%.1f", value)
        return "f/$text"
    }
}

/**
 * Camera-provided metadata parsed from the TIFF/SR2 container and the decrypted SR2SubIFD.
 */
data class Sr2Metadata(
    val make: String,
    val model: String,
    val rawWidth: Int,
    val rawHeight: Int,
    val bitsPerSample: Int,
    val compression: Int,
    val cfaPattern: String,
    val stripOffset: Int,
    val rowsPerStrip: Int,
    val stripByteCount: Int,
    val sonyRawFileType: Int,
    val previewOffset: Int,
    val previewLength: Int,
    /** Tag 0x74c3, [x0, y0, x1, y1] as stored by the camera. Validated against the R1 sensor bounds. */
    val cropRect: IntArray?,
    val sr2PrivateOffset: Int,
    val sr2SubIfdOffset: Int,
    val sr2SubIfdLength: Int,
    val sr2SubIfdKey: Int,
    val decryptedSubIfd: ByteArray,
    val decryptedEntryCount: Int,
    /** Decrypted tag 0x7300, order [R, G1, G2, B]. */
    val blackLevel: IntArray,
    /** Decrypted tag 0x7303 (as shot), order [G1, R, B, G2]. */
    val asShotWb: IntArray,
    /** Decrypted tag 0x7302 (auto), order [G1, R, B, G2]. */
    val autoWb: IntArray?,
    /** Decrypted tags 0x7480..0x7486, each order [R, G, B]. */
    val wbPresets: Map<WbPreset, IntArray>,
    val exif: ExifInfo?,
    val profiles: Map<R1ColorMode, SonyProfile> = emptyMap()
) {
    /**
     * Human-readable metadata line. Uses EXIF when present, otherwise the raw description.
     */
    fun metadataSummary(): String {
        val e = exif
        if (e != null && e.hasAnyField()) {
            val parts = mutableListOf(model)
            e.iso?.let { parts.add("ISO $it") }
            e.formatExposure()?.let { parts.add(it) }
            e.formatFNumber()?.let { parts.add(it) }
            if (parts.size > 1) return parts.joinToString(" · ")
        }
        return "$rawWidth×$rawHeight RAW · $bitsPerSample-BIT · $cfaPattern"
    }

    fun rawSummary(): String = "$rawWidth×$rawHeight RAW · $bitsPerSample-BIT · $cfaPattern"
}

/**
 * Parsed R1 raw frame. Holds only the raw strip bytes (about 20.8 MB for the sample) plus metadata,
 * so later re-renders never touch the original file or ContentResolver again.
 */
class R1RawFile(
    val metadata: Sr2Metadata,
    val rawStrip: ByteArray
) {
    val width: Int get() = metadata.rawWidth
    val height: Int get() = metadata.rawHeight

    /** Big-endian 16-bit sensor word at (x, y) in the uncropped raw frame. */
    fun pixelAt(x: Int, y: Int): Int {
        require(x in 0 until metadata.rawWidth && y in 0 until metadata.rawHeight) {
            "Raw pixel ($x, $y) outside ${metadata.rawWidth}x${metadata.rawHeight}"
        }
        val i = (y * metadata.rawWidth + x) * 2
        return ((rawStrip[i].toInt() and 0xFF) shl 8) or (rawStrip[i + 1].toInt() and 0xFF)
    }
}
