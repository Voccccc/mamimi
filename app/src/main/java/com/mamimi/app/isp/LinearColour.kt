package com.mamimi.app.isp

internal fun multiplyDoubleFloat(a: DoubleArray, b: FloatArray): FloatArray {
    val out = FloatArray(9)
    for (r in 0 until 3) {
        for (c in 0 until 3) {
            var sum = 0.0
            for (k in 0 until 3) sum += a[r * 3 + k] * b[k * 3 + c].toDouble()
            out[r * 3 + c] = sum.toFloat()
        }
    }
    return out
}

internal fun invert3x3(m: FloatArray): FloatArray? {
    val a = m[0].toDouble(); val b = m[1].toDouble(); val c = m[2].toDouble()
    val d = m[3].toDouble(); val e = m[4].toDouble(); val f = m[5].toDouble()
    val g = m[6].toDouble(); val h = m[7].toDouble(); val i = m[8].toDouble()
    val det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
    if (kotlin.math.abs(det) < 1e-12) return null
    val invDet = 1.0 / det
    return floatArrayOf(
        ((e * i - f * h) * invDet).toFloat(),
        ((c * h - b * i) * invDet).toFloat(),
        ((b * f - c * e) * invDet).toFloat(),
        ((f * g - d * i) * invDet).toFloat(),
        ((a * i - c * g) * invDet).toFloat(),
        ((c * d - a * f) * invDet).toFloat(),
        ((d * h - e * g) * invDet).toFloat(),
        ((b * g - a * h) * invDet).toFloat(),
        ((a * e - b * d) * invDet).toFloat()
    )
}

internal fun applyMode(
    standard: SonyProfile, selected: SonyProfile,
    rArr: FloatArray, gArr: FloatArray, bArr: FloatArray
) {
    if (standard === selected) return
    val relative = multiplyDoubleFloat(
        selected.matrix.map { it.toDouble() }.toDoubleArray(),
        invert3x3(standard.matrix) ?: return
    )
    for (i in rArr.indices) {
        val r = rArr[i]
        val g = gArr[i]
        val b = bArr[i]
        rArr[i] = relative[0]*r + relative[1]*g + relative[2]*b
        gArr[i] = relative[3]*r + relative[4]*g + relative[5]*b
        bArr[i] = relative[6]*r + relative[7]*g + relative[8]*b
    }
}
