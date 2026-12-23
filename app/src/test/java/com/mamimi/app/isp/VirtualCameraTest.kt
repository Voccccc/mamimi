package com.mamimi.app.isp

import org.junit.Assert.*
import org.junit.Test

class VirtualCameraTest {
    @Test fun spotPrioritisesDarkSubjectAndIgnoresBorders() {
        val plane = FloatArray(101*101) {
            if (it%101 in 35..65 && it/101 in 35..65) .04f else .65f
        }
        fun gain(m: Meter) = VirtualCamera.meter(m,plane,plane,plane,101,101)
        assertTrue(gain(Meter.SPOT) > gain(Meter.CENTER))
        assertTrue(gain(Meter.CENTER) > gain(Meter.MULTI))
        assertEquals(gain(Meter.SPOT), VirtualCamera.meter(Meter.CENTER,plane,plane,plane,
            101,101,bounds=intArrayOf(35,35,66,66)),.0001f)
    }

    @Test fun lensShadesCornersAndPreservesNeutralField() {
        val (r,g,b) = Array(3) { FloatArray(81) { 1f } }
        VirtualCamera.lens(Lens.COMPACT,r,g,b,9,9,9,9,1,0) { false }
        assertEquals(1f,r[40],0f)
        assertTrue(r[0] < r[40])
        assertEquals(r[0],r[80],.00001f)
        assertArrayEquals(r,g,0f)
        assertArrayEquals(g,b,0f)
    }

    @Test fun mosaicReconstructsFlatFieldsAndSpreadsSinglePhotosites() {
        for (sensor in listOf(CcdSensor.F828,CcdSensor.V3)) {
            fun capture(mosaic: Boolean, spike: Boolean): FloatArray {
                val (r,g,b) = Array(3) { FloatArray(81) { .2f } }
                if (spike) r[40] = .8f
                CcdCapture.apply(r,g,b,9,9,IspSettings(sensor=sensor,noise=CcdNoise.OFF,mosaic=mosaic),100,1f,0)
                return r
            }
            assertArrayEquals(capture(false,false),capture(true,false),.00001f)
            assertTrue(capture(true,true)[41] > capture(false,true)[41])
        }
    }
}
