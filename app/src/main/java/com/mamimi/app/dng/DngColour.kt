package com.mamimi.app.dng

import com.mamimi.app.isp.invert3x3
import com.mamimi.app.isp.multiplyDoubleFloat

internal object DngColour {
    private fun kelvin(id: Int?) = when (id) {
        17, 3 -> 2856.0
        18 -> 4874.0
        19 -> 6774.0
        20, 1, 4 -> 5503.0
        21, 10 -> 6504.0
        22, 11 -> 7504.0
        23 -> 5003.0
        24 -> 3200.0
        else -> null
    }

    private fun blend(a: FloatArray?, b: FloatArray?, t: Float): FloatArray? {
        if (a?.size != 9) return b?.takeIf { it.size == 9 }
        if (b?.size != 9) return a
        return FloatArray(9) { a[it] + (b[it]-a[it])*t }
    }

    private fun white(m: FloatArray) = DoubleArray(3) {
        val i = 3*it
        (m[i]+m[i+1]+m[i+2]).toDouble()
    }

    private fun product(a: FloatArray, b: FloatArray) =
        multiplyDoubleFloat(DoubleArray(9) { a[it].toDouble() }, b)

    // Individual camera to reference camera, per DNG chapter 6.
    private fun reference(m: DngMetadata, t: Float): FloatArray? {
        val cc = blend(m.cameraCalibration1,m.cameraCalibration2,t)
        val ab = m.analogBalance
        if (cc == null && ab == null) return null
        return invert3x3(FloatArray(9) { i ->
            val value = cc?.get(i) ?: if (i%4 == 0) 1f else 0f
            value * (ab?.get(i/3) ?: 1f)
        })
    }

    // Inverse ColorMatrix expects unbalanced samples. Cancel the caller's WB here.
    private fun inverse(m: DngMetadata, t: Float, wb: FloatArray): FloatArray? {
        val inv = invert3x3(blend(m.colorMatrix1,m.colorMatrix2,t) ?: return null) ?: return null
        val full = reference(m,t)?.let { product(inv,it) } ?: inv
        return FloatArray(9) { full[it]/wb[it%3] }
    }

    // Iterate chromaticity and reciprocal temperature with McCamy's CCT estimate.
    fun weight(m: DngMetadata, wb: FloatArray): Float {
        val low = kelvin(m.calibrationIlluminant1) ?: return 0f
        val high = kelvin(m.calibrationIlluminant2) ?: return 0f
        if (low == high || m.asShotNeutral == null) return 0f
        var t = .5f
        repeat(8) {
            val xyz = white(inverse(m,t,wb) ?: return 0f)
            val sum = xyz.sum()
            val n = (xyz[0]/sum-.3320)/(.1858-xyz[1]/sum)
            val cct = ((449*n+3525)*n+6823.3)*n+5520.33
            if (!cct.isFinite() || cct <= 0) return 0f
            val next = ((1/cct-1/low)/(1/high-1/low)).coerceIn(0.0,1.0).toFloat()
            if (kotlin.math.abs(next-t)<.0001f) return next
            t = (t+next)*.5f
        }
        return t
    }

    fun matrix(m: DngMetadata, wb: FloatArray, fromD50: DoubleArray, fromD65: DoubleArray): FloatArray? {
        val t = weight(m,wb)
        blend(m.forwardMatrix1,m.forwardMatrix2,t)?.let { forward ->
            val ref = reference(m,t) ?: return multiplyDoubleFloat(fromD50,forward)
            val unbalanced = FloatArray(9) { ref[it]/wb[it%3] }
            val neutral = white(unbalanced)
            if (neutral.any { !it.isFinite() || it <= 1e-6 }) return multiplyDoubleFloat(fromD50,forward)
            val balanced = FloatArray(9) { (unbalanced[it]/neutral[it/3]).toFloat() }
            return multiplyDoubleFloat(fromD50,product(forward,balanced))
        }
        val inv = inverse(m,t,wb) ?: return null
        // Bradford adaptation directly from estimated camera white to D65.
        val cone = doubleArrayOf(.8951,.2664,-.1614, -.7502,1.7135,.0367, .0389,-.0685,1.0296)
        val transform = multiplyDoubleFloat(cone,inv)
        val src = white(transform)
        if (src.any { !it.isFinite() || it < 1e-6 }) return null
        for (i in 0..2) {
            val dst = cone[3*i]*.95047 + cone[3*i+1] + cone[3*i+2]*1.08883
            for (j in 3*i..3*i+2) transform[j] *= (dst/src[i]).toFloat()
        }
        val back = doubleArrayOf(.986993,-.147054,.159963, .432305,.518360,.049291, -.008529,.040043,.968487)
        return multiplyDoubleFloat(fromD65,multiplyDoubleFloat(back,transform))
    }
}
