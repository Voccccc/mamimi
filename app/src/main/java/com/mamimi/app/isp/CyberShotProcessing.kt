package com.mamimi.app.isp

import java.util.concurrent.CancellationException
import kotlin.math.abs

/** Shared development after sensor-specific colour conversion. Coefficients outside
 * SonyProfile are behavioral estimates, not recovered Sony firmware. */
internal object CyberShotProcessing {
    fun develop(
        srcW: Int, srcH: Int, rArr: FloatArray, gArr: FloatArray, bArr: FloatArray,
        profile: SonyProfile, exposure: Float, settings: IspSettings, iso: Int?, flash: Boolean,
        fixedGradation: Float?, isCancelled: () -> Boolean
    ): RenderResult {
        val n = srcW * srcH
        val sharpnessLevel = settings.sharpness.coerceIn(-1, 1)
        val saturation = 1f + 0.16f * settings.saturation.coerceIn(-1, 1)
        val contrast = when (settings.contrast) { -1 -> 0.85f; 1 -> 1.15f; else -> 1f }
        // Later Cyber-shots describe Clear RAW noise reduction at high sensitivity.
        // Use a small edge-aware chroma filter before the nonlinear transfer.
        if (iso != null && iso >= 800) {
            val strength = (iso / 3200f).coerceIn(0.25f, 0.8f)
            smoothChroma(srcW, srcH, rArr, gArr, bArr, strength, isCancelled)
        }
        val auto = settings.contrast == 2 && !flash
        val histogram = if (auto && fixedGradation == null) IntArray(256) else null
        for (i in 0 until n) {
            if (i % 16384 == 0 && isCancelled()) throw CancellationException()
            val r = profile.encode(rArr[i] * exposure)
            val g = profile.encode(gArr[i] * exposure)
            val b = profile.encode(bArr[i] * exposure)
            rArr[i] = r
            gArr[i] = g
            bArr[i] = b
            if (histogram != null) histogram[((0.2126f*r + 0.7152f*g + 0.0722f*b) * 255).toInt()]++
        }
        val gradation = if (!auto) 0f else fixedGradation ?: sceneCorrection(checkNotNull(histogram))
        for (i in 0 until n) {
            if (i % 16384 == 0 && isCancelled()) throw CancellationException()
            val r = rArr[i]
            val g = gArr[i]
            val b = bArr[i]
            val luma = 0.2126f*r + 0.7152f*g + 0.0722f*b
            val tone = when {
                gradation > 0 -> luma + gradation * luma * (1f-luma) * (1f-luma)
                gradation < 0 -> luma - gradation * (luma-0.5f) * 4f * luma * (1f-luma)
                else -> (luma - 0.45f) * contrast + 0.45f
            }
            val chroma = if (settings.effect == PictureEffect.OFF) saturation * contrast else 0f
            val sepia = if (settings.effect == PictureEffect.SEPIA) tone * (1f-tone) else 0f
            rArr[i] = (tone + (r-luma)*chroma + 0.32f*sepia).coerceIn(0f,1f)
            gArr[i] = (tone + (g-luma)*chroma).coerceIn(0f,1f)
            bArr[i] = (tone + (b-luma)*chroma - 0.52f*sepia).coerceIn(0f,1f)
        }

        // --- Luma-only unsharp mask with separable [1,4,6,4,1]/16 Gaussian. ---
        val hBlur = FloatArray(n)
        val rowLuma = FloatArray(srcW)
        for (y in 0 until srcH) {
            if (isCancelled()) throw CancellationException()
            val rowStart = y * srcW
            for (x in 0 until srcW) {
                val i = rowStart + x
                rowLuma[x] = 0.2126f * rArr[i] + 0.7152f * gArr[i] + 0.0722f * bArr[i]
            }
            for (x in 0 until srcW) {
                val xm2 = if (x >= 2) x - 2 else 0
                val xm1 = if (x >= 1) x - 1 else 0
                val xp1 = if (x + 1 < srcW) x + 1 else srcW - 1
                val xp2 = if (x + 2 < srcW) x + 2 else srcW - 1
                hBlur[rowStart + x] = (rowLuma[xm2] + 4f * rowLuma[xm1] + 6f * rowLuma[x] +
                    4f * rowLuma[xp1] + rowLuma[xp2]) * (1f / 16f)
            }
        }
        val vBlur = FloatArray(n)
        for (y in 0 until srcH) {
            if (isCancelled()) throw CancellationException()
            val ym2 = (if (y >= 2) y - 2 else 0) * srcW
            val ym1 = (if (y >= 1) y - 1 else 0) * srcW
            val y0 = y * srcW
            val yp1 = (if (y + 1 < srcH) y + 1 else srcH - 1) * srcW
            val yp2 = (if (y + 2 < srcH) y + 2 else srcH - 1) * srcW
            for (x in 0 until srcW) {
                vBlur[y0 + x] = (hBlur[ym2 + x] + 4f * hBlur[ym1 + x] + 6f * hBlur[y0 + x] +
                    4f * hBlur[yp1 + x] + hBlur[yp2 + x]) * (1f / 16f)
            }
        }
        val sharpenAmount = when (sharpnessLevel) {
            -1 -> 0.15f
            0 -> 0.45f
            else -> 0.85f
        }
        val detailThreshold = 2.0f / 255f
        for (y in 0 until srcH) {
            if (isCancelled()) throw CancellationException()
            val rowStart = y * srcW
            for (x in 0 until srcW) {
                val i = rowStart + x
                val r = rArr[i]
                val g = gArr[i]
                val b = bArr[i]
                val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
                val detail = luma - vBlur[i]
                if (detail > detailThreshold || detail < -detailThreshold) {
                    val d = sharpenAmount * detail
                    rArr[i] = (r + d).coerceIn(0f, 1f)
                    gArr[i] = (g + d).coerceIn(0f, 1f)
                    bArr[i] = (b + d).coerceIn(0f, 1f)
                }
            }
        }

        // --- Quantise to opaque ARGB, measure mean luma, apply orientation. ---
        val pixels = IntArray(n)
        var lumaSum = 0.0
        for (i in 0 until n) {
            val r8 = (rArr[i] * 255f + 0.5f).toInt().coerceIn(0, 255)
            val g8 = (gArr[i] * 255f + 0.5f).toInt().coerceIn(0, 255)
            val b8 = (bArr[i] * 255f + 0.5f).toInt().coerceIn(0, 255)
            pixels[i] = (0xFF shl 24) or (r8 shl 16) or (g8 shl 8) or b8
            lumaSum += (0.2126f * r8 + 0.7152f * g8 + 0.0722f * b8) / 255.0
        }
        val meanLuma = (lumaSum / n).toFloat()

        return RenderResult(srcW, srcH, pixels, meanLuma, 0, exposure, gradation)
    }

    // Positive lifts a dark foreground against highlights. Negative expands flat scenes.
    internal fun sceneCorrection(hist: IntArray): Float {
        val total = hist.sum()
        if (total == 0) return 0f
        fun percentile(p: Float): Float {
            var count = 0
            for (i in hist.indices) {
                count += hist[i]
                if (count >= p * total) return i / 255f
            }
            return 1f
        }
        val low = percentile(0.05f)
        val high = percentile(0.95f)
        val median = percentile(0.5f)
        return when {
            high > 0.78f && median < 0.38f -> ((0.38f - median) * 3f).coerceAtMost(0.85f)
            high - low < 0.42f -> -((0.42f - high + low) * 0.9f).coerceAtMost(0.3f)
            else -> 0f
        }
    }

    private fun smoothChroma(
        w: Int, h: Int, r: FloatArray, g: FloatArray, b: FloatArray,
        strength: Float, cancelled: () -> Boolean
    ) {
        // Retain one original row so the result never depends on traversal order.
        val above = FloatArray(w * 3)
        for (y in 0 until h) {
            if (cancelled()) throw CancellationException()
            var leftR = r[y*w]
            var leftG = g[y*w]
            var leftB = b[y*w]
            for (x in 0 until w) {
                val i = y*w + x
                val j = 3*x
                val l = 0.2126f*r[i] + 0.7152f*g[i] + 0.0722f*b[i]
                var dr = 0f
                var db = 0f
                var count = 0
                for (k in 0..3) {
                    if ((k == 0 && x == 0) || (k == 1 && y == 0) ||
                        (k == 2 && x == w-1) || (k == 3 && y == h-1)) continue
                    val p = if (k == 2) i+1 else i+w
                    val nr = when (k) { 0 -> leftR; 1 -> above[j]; else -> r[p] }
                    val ng = when (k) { 0 -> leftG; 1 -> above[j+1]; else -> g[p] }
                    val nb = when (k) { 0 -> leftB; 1 -> above[j+2]; else -> b[p] }
                    val nl = 0.2126f*nr + 0.7152f*ng + 0.0722f*nb
                    if (abs(nl-l) < 0.008f + 0.12f*l) {
                        dr += nr - nl
                        db += nb - nl
                        count++
                    }
                }
                leftR = r[i]
                leftG = g[i]
                leftB = b[i]
                above[j] = leftR
                above[j+1] = leftG
                above[j+2] = leftB
                if (count > 0) {
                    r[i] += strength * (l + dr/count - r[i])
                    b[i] += strength * (l + db/count - b[i])
                    g[i] = (l - 0.2126f*r[i] - 0.0722f*b[i]) / 0.7152f
                }
            }
        }
    }
}
