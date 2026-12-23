package com.mamimi.app.dng

import com.mamimi.app.isp.IspSettings
import com.mamimi.app.isp.R1ColorMode
import com.mamimi.app.isp.RenderResult
import java.util.concurrent.CancellationException
import com.mamimi.app.isp.CyberShotProcessing
import com.mamimi.app.isp.SonyProfile
import com.mamimi.app.isp.applyMode
import com.mamimi.app.isp.multiplyDoubleFloat
import com.mamimi.app.isp.invert3x3
import com.mamimi.app.isp.CcdCapture
import com.mamimi.app.isp.Meter
import com.mamimi.app.isp.VirtualCamera

/**
 * DNG/RAW imaging pipeline. Works from the cached camera-space linear RGB floats produced by
 * [DngDecoder] so control changes never re-decode the raw sensor stream.
 *
 * Stages: AsShotNeutral white balance -> ForwardMatrix1/2 (or inverse ColorMatrix) ->
 * Bradford D50→D65 + XYZ→linear sRGB -> meter -> optional CCD capture -> relative Sony mode matrix ->
 * shared Cyber-shot development -> EXIF orientation.
 */
object DngPipeline {

    const val AUTO_EXPOSURE_TARGET = 0.12
    const val MIN_EXPOSURE_GAIN = 0.25
    const val MAX_EXPOSURE_GAIN = 64.0


    private val BRADFORD_D50_TO_D65 = doubleArrayOf(
        0.9555766, -0.0230393, 0.0631636,
        -0.0282895, 1.0099416, 0.0210077,
        0.0122982, -0.0204830, 1.3299098
    )

    private val XYZ_D65_TO_SRGB = doubleArrayOf(
        3.2404542, -1.5371385, -0.4985314,
        -0.9692660, 1.8760108, 0.0415560,
        0.0556434, -0.2040259, 1.0572252
    )

    private val IDENTITY = floatArrayOf(
        1f, 0f, 0f,
        0f, 1f, 0f,
        0f, 0f, 1f
    )

    /** White-balance gains from AsShotNeutral, normalised so the green gain is 1. */
    fun wbGains(metadata: DngMetadata): FloatArray {
        val neutral = metadata.asShotNeutral
        if (neutral != null && neutral.size == 3 && neutral.all { it > 0f }) {
            val invR = 1.0 / neutral[0]
            val invG = 1.0 / neutral[1]
            val invB = 1.0 / neutral[2]
            return floatArrayOf(
                (invR / invG).toFloat(),
                1f,
                (invB / invG).toFloat()
            )
        }
        return floatArrayOf(1f, 1f, 1f)
    }

    /** White-balanced camera RGB -> linear sRGB matrix (3×3 row-major). */
    fun colourMatrix(metadata: DngMetadata, legacy: Boolean = false): FloatArray {
        val toSrgb = multiply3x3(XYZ_D65_TO_SRGB, BRADFORD_D50_TO_D65)
        if (!legacy) return DngColour.matrix(metadata, wbGains(metadata), toSrgb, XYZ_D65_TO_SRGB) ?: IDENTITY
        val cameraToXyz: FloatArray = when {
            metadata.forwardMatrix1 != null && metadata.forwardMatrix1.size == 9 -> metadata.forwardMatrix1
            metadata.forwardMatrix2 != null && metadata.forwardMatrix2.size == 9 -> metadata.forwardMatrix2
            metadata.colorMatrix1 != null && metadata.colorMatrix1.size == 9 ->
                invert3x3(metadata.colorMatrix1) ?: IDENTITY
            metadata.colorMatrix2 != null && metadata.colorMatrix2.size == 9 ->
                invert3x3(metadata.colorMatrix2) ?: IDENTITY
            else -> IDENTITY
        }
        val full = multiplyDoubleFloat(toSrgb, cameraToXyz)
        return full
    }

    /**
     * Renders the cached linear image with [settings]. DNG ignores [IspSettings.wb] and always uses
     * the camera's AsShotNeutral/colour matrices.
     */
    fun render(
        image: DngLinearImage,
        settings: IspSettings,
        isCancelled: () -> Boolean = { false }
    ): RenderResult {
        val startNanos = System.nanoTime()
        val srcW = image.width
        val srcH = image.height
        val n = srcW * srcH
        if (n <= 0 || image.rgb.size != n * 3) {
            throw IllegalArgumentException(
                "Cached DNG image dimensions inconsistent with pixel buffer"
            )
        }
        val rgb = image.rgb
        val wb = wbGains(image.metadata)
        val m = colourMatrix(image.metadata, settings.legacyColour)

        val rArr = FloatArray(n)
        val gArr = FloatArray(n)
        val bArr = FloatArray(n)

        // --- WB + colour matrix -> linear sRGB; accumulate Rec.709 linear luminance. ---
        var lumaLinearSum = 0.0
        for (y in 0 until srcH) {
            if (isCancelled()) throw CancellationException()
            val rowStart = y * srcW
            for (x in 0 until srcW) {
                val i = rowStart + x
                val si = i * 3
                val rW = rgb[si] * wb[0]
                val gW = rgb[si + 1] * wb[1]
                val bW = rgb[si + 2] * wb[2]
                var r = m[0] * rW + m[1] * gW + m[2] * bW
                var g = m[3] * rW + m[4] * gW + m[5] * bW
                var b = m[6] * rW + m[7] * gW + m[8] * bW
                if (r < 0f) r = 0f
                if (g < 0f) g = 0f
                if (b < 0f) b = 0f
                rArr[i] = r
                gArr[i] = g
                bArr[i] = b
                lumaLinearSum += 0.2126 * r + 0.7152 * g + 0.0722 * b
            }
        }

        // --- Auto exposure to mean Rec.709 luminance 0.12. ---
        val meanLinearLuma = lumaLinearSum / n.toDouble()
        val exposureGain = image.suggestedExposureGain ?: if (settings.meter == Meter.S26 && image.metadata.supportsS26Meter) {
            // Preserve the recorded exposure with 1/3 EV of headroom for the R1 curve.
            0.7937005f
        } else if (settings.meter != Meter.ORIGINAL && settings.meter != Meter.S26) {
            val meta = image.metadata
            val area = meta.activeArea ?: intArrayOf(0,0,meta.height,meta.width)
            val origin = meta.defaultCropOrigin ?: intArrayOf(0,0)
            val crop = meta.defaultCropSize?.let {
                val x = area[1]+origin[0]
                val y = area[0]+origin[1]
                intArrayOf(y,x,y+it[1],x+it[0]).takeIf { box ->
                    x >= area[1] && y >= area[0] && box[2] in y+1..area[2] && box[3] in x+1..area[3]
                }
            } ?: area
            VirtualCamera.meter(settings.meter,rArr,gArr,bArr,srcW,srcH,image.sensorStep,crop,meta.baselineExposure)
        } else if (meanLinearLuma > 0.0) {
            (AUTO_EXPOSURE_TARGET / meanLinearLuma).coerceIn(MIN_EXPOSURE_GAIN, MAX_EXPOSURE_GAIN)
        } else {
            MAX_EXPOSURE_GAIN
        }.toFloat()

        VirtualCamera.lens(settings.lens,rArr,gArr,bArr,srcW,srcH,image.metadata.width,
            image.metadata.height,image.sensorStep,image.sensorY,isCancelled)
        CcdCapture.apply(
            rArr, gArr, bArr, srcW, srcH, settings, image.metadata.iso, exposureGain,
            image.metadata.noiseSeed, step = image.sensorStep, originY = image.sensorY, cancelled = isCancelled
        )
        applyMode(SonyProfile.reference(R1ColorMode.STANDARD), SonyProfile.reference(settings.colorMode),
            rArr, gArr, bArr)
        val result = CyberShotProcessing.develop(
            srcW, srcH, rArr, gArr, bArr, SonyProfile.reference(settings.colorMode),
            exposureGain, settings, image.metadata.iso, image.metadata.flashFired,
            image.fixedGradation, isCancelled
        )
        val oriented = OrientationTransform.apply(result.pixels, srcW, srcH, image.metadata.orientation)
        return result.copy(
            width = oriented.width, height = oriented.height, pixels = oriented.pixels,
            renderTimeMs = (System.nanoTime() - startNanos) / 1_000_000L
        )
    }

    private fun multiply3x3(a: DoubleArray, b: DoubleArray): DoubleArray {
        val out = DoubleArray(9)
        for (r in 0 until 3) {
            for (c in 0 until 3) {
                var sum = 0.0
                for (k in 0 until 3) sum += a[r * 3 + k] * b[k * 3 + c]
                out[r * 3 + c] = sum
            }
        }
        return out
    }


}

data class OrientedPixels(val width: Int, val height: Int, val pixels: IntArray)

/** EXIF orientation 1–8 applied to quantised ARGB pixels only at output time. */
object OrientationTransform {
    fun dimensions(width: Int, height: Int, orientation: Int): Pair<Int, Int> = when (orientation) {
        in 1..4 -> width to height
        in 5..8 -> height to width
        else -> throw DngFormatException("Unsupported orientation $orientation")
    }

    fun apply(pixels: IntArray, width: Int, height: Int, orientation: Int): OrientedPixels {
        if (orientation == 1) return OrientedPixels(width, height, pixels)
        val (outW, outH) = dimensions(width, height, orientation)
        if (pixels.size != width * height) {
            throw IllegalArgumentException("Pixel buffer size does not match ${width}×$height")
        }
        val out = IntArray(pixels.size)
        // Source X advances along a row or column in the destination.
        val transpose = orientation >= 5
        val reverseX = orientation in listOf(2, 3, 7, 8)
        val reverseY = orientation in listOf(3, 4, 6, 7)
        val stride = (if (transpose) outW else 1) * (if (reverseX) -1 else 1)
        for (y in 0 until height) {
            val row = if (reverseY) height - 1 - y else y
            val first = if (reverseX) width - 1 else 0
            var dest = if (transpose) first * outW + row else row * outW + first
            for (x in 0 until width) {
                out[dest] = pixels[y * width + x]
                dest += stride
            }
        }
        return OrientedPixels(outW, outH, out)
    }
}
