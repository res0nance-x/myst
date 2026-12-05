package com.myst.app.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * In-place radix-2 Cooley-Tukey 1D and 2D Fast Fourier Transform plus Hann window helper.
 */
object Fft2D {

    private class FftPlan(val n: Int) {
        val bitRev = IntArray(n)
        val stageCos = ArrayList<FloatArray>()
        val stageSin = ArrayList<FloatArray>()

        init {
            var j = 0
            for (i in 0 until n) {
                bitRev[i] = j
                var bit = n shr 1
                while (bit > 0 && (j and bit) != 0) {
                    j = j xor bit
                    bit = bit shr 1
                }
                j = j xor bit
            }

            var len = 2
            while (len <= n) {
                val half = len shr 1
                val cosArr = FloatArray(half)
                val sinArr = FloatArray(half)
                val angleStep = -2.0 * PI / len
                for (k in 0 until half) {
                    val a = angleStep * k
                    cosArr[k] = cos(a).toFloat()
                    sinArr[k] = sin(a).toFloat()
                }
                stageCos.add(cosArr)
                stageSin.add(sinArr)
                len = len shl 1
            }
        }
    }

    private val planCache = HashMap<Int, FftPlan>()

    @Synchronized
    private fun getPlan(n: Int): FftPlan = planCache.getOrPut(n) { FftPlan(n) }

    /**
     * Computes an in-place radix-2 1D FFT of length `n` (must be a power of two).
     */
    fun fft1d(real: FloatArray, imag: FloatArray, inverse: Boolean = false) {
        val n = real.size
        require(n > 0 && (n and (n - 1)) == 0) { "FFT length must be a power of 2, got $n" }
        require(imag.size == n) { "real and imag arrays must have the same length" }

        val plan = getPlan(n)
        val bitRev = plan.bitRev
        for (i in 0 until n) {
            val j = bitRev[i]
            if (i < j) {
                val tr = real[i]
                real[i] = real[j]
                real[j] = tr
                val ti = imag[i]
                imag[i] = imag[j]
                imag[j] = ti
            }
        }

        val sign = if (inverse) -1f else 1f
        var stage = 0
        var len = 2
        while (len <= n) {
            val half = len shr 1
            val cosArr = plan.stageCos[stage]
            val sinArr = plan.stageSin[stage]

            var start = 0
            while (start < n) {
                for (k in 0 until half) {
                    val evenIdx = start + k
                    val oddIdx = evenIdx + half
                    val wRe = cosArr[k]
                    val wIm = sign * sinArr[k]
                    val oddRe = real[oddIdx]
                    val oddIm = imag[oddIdx]

                    val tRe = wRe * oddRe - wIm * oddIm
                    val tIm = wRe * oddIm + wIm * oddRe

                    val evenRe = real[evenIdx]
                    val evenIm = imag[evenIdx]
                    real[evenIdx] = evenRe + tRe
                    imag[evenIdx] = evenIm + tIm
                    real[oddIdx] = evenRe - tRe
                    imag[oddIdx] = evenIm - tIm
                }
                start += len
            }
            stage++
            len = len shl 1
        }

        if (inverse) {
            val invN = 1f / n.toFloat()
            for (i in 0 until n) {
                real[i] *= invN
                imag[i] *= invN
            }
        }
    }

    /**
     * Computes an in-place 2D radix-2 FFT over a square `size x size` row-major buffer.
     */
    fun fft2d(real: FloatArray, imag: FloatArray, size: Int, inverse: Boolean = false) {
        require(size > 0 && (size and (size - 1)) == 0) { "FFT size must be a power of 2, got $size" }
        require(real.size == size * size && imag.size == size * size) {
            "Expected buffer length ${size * size}"
        }

        val rowRe = FloatArray(size)
        val rowIm = FloatArray(size)

        // Transform rows
        for (y in 0 until size) {
            val offset = y * size
            System.arraycopy(real, offset, rowRe, 0, size)
            System.arraycopy(imag, offset, rowIm, 0, size)
            fft1d(rowRe, rowIm, inverse)
            System.arraycopy(rowRe, 0, real, offset, size)
            System.arraycopy(rowIm, 0, imag, offset, size)
        }

        // Transform columns
        for (x in 0 until size) {
            for (y in 0 until size) {
                val idx = y * size + x
                rowRe[y] = real[idx]
                rowIm[y] = imag[idx]
            }
            fft1d(rowRe, rowIm, inverse)
            for (y in 0 until size) {
                val idx = y * size + x
                real[idx] = rowRe[y]
                imag[idx] = rowIm[y]
            }
        }
    }

    fun createHannWindow2d(size: Int): FloatArray {
        val window1d = FloatArray(size) { i ->
            (0.5 * (1.0 - cos(2.0 * PI * i / (size - 1).coerceAtLeast(1)))).toFloat()
        }
        val window2d = FloatArray(size * size)
        for (y in 0 until size) {
            val wy = window1d[y]
            val rowOffset = y * size
            for (x in 0 until size) {
                window2d[rowOffset + x] = wy * window1d[x]
            }
        }
        return window2d
    }
}
