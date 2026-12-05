package com.myst.app.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class Fft2DTest {

    @Test
    fun `2D FFT peak lands on exact carrier frequency bin`() {
        val size = 128
        val periodPx = 10f
        val angleDeg = 30.0
        val rad = angleDeg * PI / 180.0
        val u = (cos(rad) / periodPx).toFloat()
        val v = (sin(rad) / periodPx).toFloat()

        val real = FloatArray(size * size)
        val imag = FloatArray(size * size)
        val window = Fft2D.createHannWindow2d(size)

        for (y in 0 until size) {
            for (x in 0 until size) {
                val idx = y * size + x
                real[idx] = cos(2.0 * PI * (u * x + v * y)).toFloat() * window[idx]
            }
        }

        Fft2D.fft2d(real, imag, size, inverse = false)

        // Find peak in the positive-x half-plane
        var bestX = 0
        var bestY = 0
        var bestMag = -1f
        for (y in 0 until size) {
            for (x in 1 until size / 2) {
                val idx = y * size + x
                val mag = real[idx] * real[idx] + imag[idx] * imag[idx]
                if (mag > bestMag) {
                    bestMag = mag
                    bestX = x
                    bestY = y
                }
            }
        }

        val signedY = if (bestY > size / 2) bestY - size else bestY
        val expectedBinX = u * size
        val expectedBinY = v * size

        assertEquals(expectedBinX.roundToInt(), bestX)
        assertEquals(expectedBinY.roundToInt(), signedY)

        // Round-trip inverse FFT checks
        Fft2D.fft2d(real, imag, size, inverse = true)
        val centerIdx = (size / 2) * size + (size / 2)
        val expectedCenter = cos(2.0 * PI * (u * (size / 2) + v * (size / 2))).toFloat()
        assertTrue(kotlin.math.abs(real[centerIdx] - expectedCenter) < 1e-3f)
    }
}
