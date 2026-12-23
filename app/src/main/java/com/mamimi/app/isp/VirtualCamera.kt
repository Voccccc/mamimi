package com.mamimi.app.isp

import java.util.concurrent.CancellationException
import kotlin.math.*

enum class Lens(val label: String) { OFF("OFF"), ZOOM("ZOOM"), COMPACT("COMPACT") }
enum class Meter(val label: String) { ORIGINAL("ORIGINAL"), MULTI("MULTI"), CENTER("CENTER"), SPOT("SPOT"), S26("S26") }

internal object VirtualCamera {
    // Estimate exposure only once on the whole proxy. Bounds are in source coordinates.
    fun meter(mode: Meter, r: FloatArray, g: FloatArray, b: FloatArray, w: Int, h: Int,
              step: Int = 1, bounds: IntArray = intArrayOf(0,0,h,w), baseline: Double = 0.0): Float {
        require(mode != Meter.ORIGINAL && mode != Meter.S26)
        val (top,left,bottom,right) = bounds
        val prior = 2.0.pow(baseline.coerceIn(-4.0, 5.0))
        // Aggregate a 7 x 5 grid for Multi. Average within a zone before taking logs
        // so a few black pixels cannot dominate a textured subject.
        val sums = DoubleArray(35)
        val counts = IntArray(35)
        var total = 0.0
        var sum = 0.0
        var bright = 0.0
        val stride = max(1, min(w,h) / 384)
        for (y in 0 until h step stride) {
            if (y * step !in top until bottom) continue
            val dy = (2.0*y*step + 1 - top - bottom) / (bottom-top)
            for (x in 0 until w step stride) {
                if (x * step !in left until right) continue
                val dx = (2.0*x*step + 1 - left - right) / (right-left)
                val d = dx*dx + dy*dy
                val weight = when (mode) {
                    Meter.SPOT -> if (d <= .0256) 1.0 else continue
                    Meter.CENTER -> .1 + exp(-4*d)
                    else -> 1.0 / (1.0 + d)
                }
                val i = y*w+x
                val l = prior * (.2126*r[i] + .7152*g[i] + .0722*b[i]).coerceAtLeast(0.0)
                if (mode == Meter.MULTI) {
                    val zone = ((dy+1)*2.5).toInt().coerceIn(0,4)*7 + ((dx+1)*3.5).toInt().coerceIn(0,6)
                    sums[zone] += l
                    counts[zone]++
                    continue
                }
                sum += weight * ln(.005 + l)
                bright += weight * ((l-.5)/.5).coerceIn(0.0,1.0)
                total += weight
            }
        }
        for (zone in sums.indices) {
            if (counts[zone] == 0) continue
            val dx = (zone%7-3)/3.5
            val dy = (zone/7-2)/2.5
            val weight = 1.0/(1+dx*dx+dy*dy)
            val level = sums[zone]/counts[zone]
            sum += weight*ln(.005+level)
            bright += weight*((level-.5)/.5).coerceIn(0.0,1.0)
            total += weight
        }
        if (total == 0.0) return prior.toFloat()
        val correction = .125 / exp(sum / total)
        // Multi keeps some of the camera exposure and restrains backlit highlights.
        val gain = if (mode == Meter.MULTI) correction.pow(.65) / (1 + bright/total) else correction
        return (prior * gain).coerceIn(.25,64.0).toFloat()
    }

    // One-pixel support. Radial lateral colour, corner falloff and a field-dependent PSF.
    fun lens(model: Lens, r: FloatArray, g: FloatArray, b: FloatArray, w: Int, h: Int,
             fullW: Int, fullH: Int, step: Int, start: Int, cancelled: () -> Boolean) {
        if (model == Lens.OFF) return
        val strength = if (model == Lens.COMPACT) 1f else .52f
        val temp = FloatArray(w*h)
        for ((channel, plane) in arrayOf(r,g,b).withIndex()) {
            plane.copyInto(temp)
            for (y in 0 until h) {
                if (cancelled()) throw CancellationException()
                val dy = (2f*(start + y*step)+1)/fullH - 1
                for (x in 0 until w) {
                    val dx = (2f*x*step+1)/fullW - 1
                    val radius = .5f*(dx*dx+dy*dy)
                    val i = y*w+x
                    val center = temp[i]
                    val left = if (x==0) center else temp[i-1]
                    val right = if (x==w-1) center else temp[i+1]
                    val top = if (y==0) center else temp[i-w]
                    val bottom = if (y==h-1) center else temp[i+w]
                    val blur = strength*(.12f+.42f*radius)/step
                    val shift = (1-channel)*strength*.21f*radius/step
                    val sx = shift*dx
                    val sy = shift*dy
                    val value = center + blur*(.25f*(left+right+top+bottom)-center) +
                        abs(sx)*((if (sx>0) right else left)-center) +
                        abs(sy)*((if (sy>0) bottom else top)-center)
                    plane[i] = value*(1f-.33f*strength*radius*radius)
                }
            }
        }
    }
}
