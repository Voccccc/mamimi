package com.mamimi.app.isp

import java.util.concurrent.CancellationException


/**
 * Stage-based half-resolution R1 imaging pipeline. Pure Kotlin/JVM (no Android imports) so the same
 * code is exercised by JUnit tests and by the app.
 *
 * Stages: decode + 2x2 demosaic proxy + crop -> black subtraction/normalise -> white balance ->
 * per-shot matrix -> measured mode transfer -> shared tone, chroma and detail processing.
 */
object R1Pipeline {

    const val CROP_X0 = 16
    const val CROP_Y0 = 8
    const val CROP_WIDTH = 3888
    const val CROP_HEIGHT = 2592
    const val OUTPUT_WIDTH = CROP_WIDTH / 2 // 1944
    const val OUTPUT_HEIGHT = CROP_HEIGHT / 2 // 1296

    // Fit to SR2 preview patch averages. Input is black-subtracted 14-bit sample units.
    private const val RAW_TO_CURVE = 0.30f / 4095f

    /**
     * Runs the full pipeline on a parsed raw frame. [isCancelled] is polled between rows so a UI
     * re-render can abandon an in-flight pass quickly; cancellation throws [CancellationException].
     */
    fun render(
        raw: R1RawFile,
        settings: IspSettings,
        isCancelled: () -> Boolean = { false }
    ): RenderResult {
        val startNanos = System.nanoTime()
        val meta = raw.metadata
        val rawWidth = meta.rawWidth
        val rawHeight = meta.rawHeight
        val strip = raw.rawStrip
        val crop = meta.cropRect?.takeIf {
            it.size == 4 && it[0] % 2 == 0 && it[1] % 2 == 0 &&
                it[2] - it[0] == CROP_WIDTH && it[3] - it[1] == CROP_HEIGHT &&
                it[2] <= rawWidth && it[3] <= rawHeight
        }
        val originX = crop?.get(0) ?: CROP_X0
        val originY = crop?.get(1) ?: CROP_Y0
        if (rawWidth < originX + CROP_WIDTH || rawHeight < originY + CROP_HEIGHT) {
            throw IllegalArgumentException("RAW frame ${rawWidth}x$rawHeight is too small for the R1 crop")
        }
        val requiredStripBytes = rawWidth.toLong() * rawHeight.toLong() * 2L
        if (strip.size.toLong() < requiredStripBytes) {
            throw IllegalArgumentException("Raw strip is shorter than the declared frame")
        }

        val outW = OUTPUT_WIDTH
        val outH = OUTPUT_HEIGHT
        val n = outW * outH
        val black = meta.blackLevel
        val blackR = black[0].toFloat()
        val blackG1 = black[1].toFloat()
        val blackG2 = black[2].toFloat()
        val blackB = black[3].toFloat()
        val profile = meta.profiles[settings.colorMode] ?: SonyProfile.reference(settings.colorMode)
        // With CCD enabled, first make scene RGB using Standard. Apply the selected
        // style relative to that same shot's Standard matrix after virtual capture.
        val standard = meta.profiles[R1ColorMode.STANDARD] ?: SonyProfile.reference(R1ColorMode.STANDARD)
        val m = if (settings.sensor == CcdSensor.OFF) profile.matrix else standard.matrix
        val invDenom = RAW_TO_CURVE

        val (rGain, bGain) = wbGains(settings.wb, meta)

        val rArr = FloatArray(n)
        val gArr = FloatArray(n)
        val bArr = FloatArray(n)

        // -------------------------------------------------------------------------------------
        // Stage 1-4: decode 2x2 GRBG blocks, black-subtract/normalise, average G, WB, matrix.
        // The 2x2 block average is a half-resolution demosaic *proxy*, not a real demosaic.
        // -------------------------------------------------------------------------------------
        var idx = 0
        for (oy in 0 until outH) {
            if (isCancelled()) throw CancellationException()
            val sy = originY + oy * 2
            val topRow = sy * rawWidth * 2
            val bottomRow = topRow + rawWidth * 2
            for (ox in 0 until outW) {
                val sx = originX + ox * 2
                val top = topRow + sx * 2
                val bottom = bottomRow + sx * 2

                // CFAPattern2 = [1,0,2,1] (GRBG): G1 at even/even, R at even/odd,
                // B at odd/even, G2 at odd/odd.
                val g1Raw = be16(strip[top], strip[top + 1])
                val rRaw = be16(strip[top + 2], strip[top + 3])
                val bRaw = be16(strip[bottom], strip[bottom + 1])
                val g2Raw = be16(strip[bottom + 2], strip[bottom + 3])

                val rLin = ((rRaw - blackR) * invDenom).coerceIn(0f, 1f)
                val g1Lin = ((g1Raw - blackG1) * invDenom).coerceIn(0f, 1f)
                val g2Lin = ((g2Raw - blackG2) * invDenom).coerceIn(0f, 1f)
                val bLin = ((bRaw - blackB) * invDenom).coerceIn(0f, 1f)
                val gLin = 0.5f * (g1Lin + g2Lin)

                val rWb = rLin * rGain
                val bWb = bLin * bGain

                var rC = m[0] * rWb + m[1] * gLin + m[2] * bWb
                var gC = m[3] * rWb + m[4] * gLin + m[5] * bWb
                var bC = m[6] * rWb + m[7] * gLin + m[8] * bWb
                if (rC < 0f) rC = 0f
                if (gC < 0f) gC = 0f
                if (bC < 0f) bC = 0f

                rArr[idx] = rC
                gArr[idx] = gC
                bArr[idx] = bC
                idx++
            }
        }

        val exposure = if (settings.meter == Meter.ORIGINAL || settings.meter == Meter.S26) 1f else
            VirtualCamera.meter(settings.meter,rArr,gArr,bArr,outW,outH).let { gain ->
                // Native SR2 already has a measured exposure and a matching camera curve.
                if (settings.meter == Meter.MULTI) kotlin.math.sqrt(kotlin.math.sqrt(gain)) else gain
            }
        VirtualCamera.lens(settings.lens,rArr,gArr,bArr,outW,outH,outW,outH,1,0,isCancelled)
        if (settings.sensor != CcdSensor.OFF) {
            CcdCapture.apply(
                rArr, gArr, bArr, outW, outH, settings, meta.exif?.iso, exposure,
                CcdCapture.seed(strip), 2, originX, originY, isCancelled
            )
            applyMode(standard, profile, rArr, gArr, bArr)
        }
        val result = CyberShotProcessing.develop(
            outW, outH, rArr, gArr, bArr, profile, exposure, settings,
            meta.exif?.iso, meta.exif?.flashFired == true, null, isCancelled
        )
        return result.copy(renderTimeMs = (System.nanoTime() - startNanos) / 1_000_000L)
    }

    private fun be16(hi: Byte, lo: Byte): Int =
        ((hi.toInt() and 0xFF) shl 8) or (lo.toInt() and 0xFF)

    private fun wbGains(preset: WbPreset, meta: Sr2Metadata): Pair<Float, Float> {
        fun autoGains(): Pair<Float, Float> {
            val asShot = meta.asShotWb
            if (asShot.size == 4 && asShot[0] > 0) {
                return Pair(asShot[1].toFloat() / asShot[0], asShot[2].toFloat() / asShot[0])
            }
            val auto = meta.autoWb
            if (auto != null && auto.size == 4 && auto[0] > 0) {
                return Pair(auto[1].toFloat() / auto[0], auto[2].toFloat() / auto[0])
            }
            return Pair(1f, 1f)
        }
        if (preset == WbPreset.AUTO) return autoGains()
        val rgb = meta.wbPresets[preset] ?: return autoGains()
        if (rgb.size != 3 || rgb[1] <= 0) return autoGains()
        return Pair(rgb[0].toFloat() / rgb[1], rgb[2].toFloat() / rgb[1])
    }
}

/** Convenience top-level entry point for JVM callers/tests: `render(raw, settings)`. */
fun render(raw: R1RawFile, settings: IspSettings): RenderResult = R1Pipeline.render(raw, settings)
