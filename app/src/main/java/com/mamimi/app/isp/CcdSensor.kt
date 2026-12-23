package com.mamimi.app.isp

import java.util.concurrent.CancellationException
import kotlin.math.sqrt

enum class CcdSensor(val label: String) {
    OFF("OFF"), F828("F828"), V3("V3")
}

enum class CcdNoise(val label: String) {
    OFF("OFF"), LOW("LOW"), AUTO("AUTO"), HIGH("HIGH")
}

/**
 * Virtual capture in linear scene RGB, before Sony mode selection and tone processing.
 * See SONY_PROCESSING.md for the calibration data and the assumed sensor parameters.
 */
internal object CcdCapture {
    // Sensor coordinates make the same photosite stable across preview, bands and edits.
    // Separate the scene-dependent noise seed from the fixed column pattern.
    fun seed(bytes: ByteArray): Int {
        var hash = bytes.size
        for (i in 0 until 128) {
            hash = hash * 31 + bytes[(bytes.size.toLong() * i / 128).toInt()]
        }
        return hash
    }

    private fun gaussianApprox(key: Int): Float {
        var v = key
        v = (v xor (v ushr 16)) * 0x7feb352d
        v = (v xor (v ushr 15)) * 0x846ca68b.toInt()
        v = v xor (v ushr 16)
        val sum = (v and 255) + ((v ushr 8) and 255) + ((v ushr 16) and 255) + (v ushr 24)
        return (sum - 510) * 0.006765875f
    }

    private fun readout(
        signal: Float, key: Int, shot: Float, readVariance: Float, bias: Float
    ): Float {
        val level = signal.coerceIn(0f, 1f)
        val noisy = if (shot == 0f) level else
            level + bias + gaussianApprox(key) * sqrt(level * shot + readVariance)
        return (noisy.coerceIn(0f, 1f) * 4095f + 0.5f).toInt() / 4095f
    }

    private fun fRed(cr: Float, cg: Float, cb: Float) = .596184f*cr + .287903f*cg + .115913f*cb
    private fun fGreen(cr: Float, cg: Float, cb: Float) = -.004328f*cr + .776859f*cg + .227469f*cb
    private fun fBlue(cr: Float, cg: Float, cb: Float) = -.003204f*cr + .225263f*cg + .777941f*cb
    private fun emerald(cr: Float, cg: Float, cb: Float) = -.059585f*cr + .719650f*cg + .339935f*cb
    private fun vRed(cr: Float, cg: Float, cb: Float) = .665302f*cr + .200449f*cg + .134249f*cb
    private fun vGreen(cr: Float, cg: Float, cb: Float) = .001103f*cr + .763248f*cg + .235649f*cb
    private fun vBlue(cr: Float, cg: Float, cb: Float) = .000267f*cr + .157213f*cg + .842520f*cb

    fun apply(
        r: FloatArray, g: FloatArray, b: FloatArray, width: Int, height: Int,
        settings: IspSettings, iso: Int?, exposure: Float, seed: Int,
        step: Int = 1, originX: Int = 0, originY: Int = 0,
        cancelled: () -> Boolean = { false }
    ) {
        if (settings.sensor == CcdSensor.OFF) return
        val four = settings.sensor == CcdSensor.F828
        val gain = when (settings.noise) {
            CcdNoise.OFF -> 0f
            CcdNoise.LOW -> 0.5f
            CcdNoise.AUTO -> ((iso ?: 100) / 100f).coerceIn(0.5f, 8f)
            CcdNoise.HIGH -> 8f
        }
        // Effective electron counts and read-floor values are estimates, not lab data.
        val shot = gain / if (four) 26000f else 16000f
        val read = shot * if (four) 6f else 7f
        val variance = read * read
        val invExposure = 1f / exposure
        val columns = FloatArray(width) { x ->
            gaussianApprox((originX + x * step) xor 0x47bc13) * read * 0.22f
        }
        // RG/EB for four filters, RG/GB for Bayer. Phase is global across bands.
        val sites = if (settings.mosaic && width > 1 && height > 1) FloatArray(width*height) else null
        if (sites != null) {
            for (y in 0 until height) {
                if (cancelled()) throw CancellationException()
                val rowKey = seed xor ((originY + y * step) * 0x1f123bb5)
                for (x in 0 until width) {
                    val i = y * width + x
                    val key = rowKey + (originX + x * step) * 0x6c8e9cf5
                    val cr = r[i] * exposure
                    val cg = g[i] * exposure
                    val cb = b[i] * exposure
                    val bias = columns[x]
                    val phase = ((y + originY / step) and 1)*2 + ((x + originX / step) and 1)
                    sites[i] = when (phase) {
                        0 -> if (four) readout(fRed(cr,cg,cb), key, shot, variance, bias) else readout(vRed(cr,cg,cb), key, shot, variance, bias)
                        3 -> if (four) readout(fBlue(cr,cg,cb), key xor 0x2b74023f, shot, variance, bias) else readout(vBlue(cr,cg,cb), key xor 0x2b74023f, shot, variance, bias)
                        2 -> if (four) readout(emerald(cr,cg,cb), key xor 0x79cc87ab, shot, variance, bias) else readout(vGreen(cr,cg,cb), key xor 0x541091a1, shot, variance, bias)
                        else -> if (four) readout(fGreen(cr,cg,cb), key xor 0x541091a1, shot, variance, bias) else readout(vGreen(cr,cg,cb), key xor 0x541091a1, shot, variance, bias)
                    }
                }
            }
        }
        for (y in 0 until height) {
            if (cancelled()) throw CancellationException()
            val rowKey = seed xor ((originY + y * step) * 0x1f123bb5)
            for (x in 0 until width) {
                val i = y * width + x
                val key = rowKey + (originX + x * step) * 0x6c8e9cf5
                val cr = r[i] * exposure
                val cg = g[i] * exposure
                val cb = b[i] * exposure
                val bias = columns[x]
                val a: Float
                val d: Float
                val c: Float
                val e: Float
                if (sites != null) {
                    val l = if (x == 0) 1 else -1
                    val u = if (y == 0) width else -width
                    val rt = if (x == width-1) -1 else 1
                    val v = if (y == height-1) -width else width
                    val horizontal = .5f*(sites[i+l]+sites[i+rt])
                    val vertical = .5f*(sites[i+u]+sites[i+v])
                    val diagonal = .25f*(sites[i+l+u]+sites[i+rt+u]+sites[i+l+v]+sites[i+rt+v])
                    val phase = ((y + originY / step) and 1)*2 + ((x + originX / step) and 1)
                    a = when (phase) { 0 -> sites[i]; 1 -> horizontal; 2 -> vertical; else -> diagonal }
                    c = when (phase) { 3 -> sites[i]; 2 -> horizontal; 1 -> vertical; else -> diagonal }
                    d = if (!four) {
                        if (phase == 1 || phase == 2) sites[i] else .5f*(horizontal+vertical)
                    } else when (phase) { 1 -> sites[i]; 0 -> horizontal; 3 -> vertical; else -> diagonal }
                    e = when (phase) { 2 -> sites[i]; 3 -> horizontal; 0 -> vertical; else -> diagonal }
                } else if (four) {
                    a = readout(fRed(cr,cg,cb), key, shot, variance, bias)
                    d = readout(fGreen(cr,cg,cb), key xor 0x541091a1, shot, variance, bias)
                    c = readout(fBlue(cr,cg,cb), key xor 0x2b74023f, shot, variance, bias)
                    e = readout(emerald(cr,cg,cb), key xor 0x79cc87ab, shot, variance, bias)
                } else {
                    a = readout(vRed(cr,cg,cb), key, shot, variance, bias)
                    d = readout(vGreen(cr,cg,cb), key xor 0x541091a1, shot, variance, bias)
                    c = readout(vBlue(cr,cg,cb), key xor 0x2b74023f, shot, variance, bias)
                    e = 0f
                }
                // White-normalized LibRaw XYZ-to-camera matrices composed with D65
                // linear sRGB-to-XYZ. Decode via the (pseudo)inverse, retaining some
                // filter cross-talk. The fourth F828 channel is synthesized.
                val red: Float
                val green: Float
                val blue: Float
                if (four) {
                    red = .85f*(1.637394f*a - .252762f*d - .003542f*c - .381090f*e) + .15f*a
                    green = .85f*(.067185f*a + .822367f*d - .530576f*c + .641024f*e) + .15f*d
                    blue = .85f*(-.000897f*a - .355147f*d + 1.415328f*c - .059284f*e) + .15f*c
                } else {
                    red = .73f*(1.503741f*a - .366694f*d - .137047f*c) + .27f*a
                    green = .73f*(-.002150f*a + 1.390810f*d - .388660f*c) + .27f*d
                    blue = .73f*(-.000075f*a - .259407f*d + 1.259482f*c) + .27f*c
                }
                r[i] = red.coerceAtLeast(0f) * invExposure
                g[i] = green.coerceAtLeast(0f) * invExposure
                b[i] = blue.coerceAtLeast(0f) * invExposure
            }
        }
    }
}
