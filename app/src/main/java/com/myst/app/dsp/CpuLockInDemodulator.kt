package com.myst.app.dsp

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin

/**
 * Reference CPU Relative Color Phase lock-in demodulator:
 * - Red & Green share the exact same 45 deg oscillator -> phiY = arg(zY * conj(zRef))
 * - Blue carries 105 deg (Cb) and 165 deg (Cr) normalized against |zRef|
 */
object CpuLockInDemodulator {

    private const val TWO_PI = 2.0 * PI
    private val SRGB_TO_LINEAR_LUT = FloatArray(256) { i ->
        (i / 255f).pow(2.2f)
    }

    fun demodulate(
        argb: IntArray,
        width: Int,
        height: Int,
        carriers: TrackedCarriers,
        gain: Float = 1.0f,
        blurScale: Float = 0.55f
    ): IntArray {
        val count = width * height
        require(argb.size == count) { "argb size must equal width * height" }

        val periodY = carriers.detectedPeriodPx.coerceIn(3f, 32f)
        val sigmaY = (periodY * blurScale).coerceAtLeast(1.5f)
        val sigmaC = (periodY * CarrierConfig.CHROMA_PERIOD_SCALE * blurScale * 1.15f).coerceAtLeast(2.0f)

        val rawRgb = FloatArray(count * 3)
        for (i in 0 until count) {
            val c = argb[i]
            val base = i * 3
            rawRgb[base] = SRGB_TO_LINEAR_LUT[(c ushr 16) and 0xFF]
            rawRgb[base + 1] = SRGB_TO_LINEAR_LUT[(c ushr 8) and 0xFF]
            rawRgb[base + 2] = SRGB_TO_LINEAR_LUT[c and 0xFF]
        }

        val lowPass = PosterEncoder.separableGaussianBlurInterleaved(rawRgb, width, height, channels = 3, sigma = sigmaC)

        // mixedRefY holds (zRef.re, zRef.im, zY.re, zY.im); mixedCbCr holds (zCb.re, zCb.im, zCr.re, zCr.im)
        val mixedRefY = FloatArray(count * 4)
        val mixedCbCr = FloatArray(count * 4)

        for (y in 0 until height) {
            val fy = y.toDouble()
            val row = y * width
            for (x in 0 until width) {
                val fx = x.toDouble()
                val idx = row + x
                val rgbIdx = idx * 3
                val outIdx = idx * 4

                val hpR = rawRgb[rgbIdx] - lowPass[rgbIdx]
                val hpG = rawRgb[rgbIdx + 1] - lowPass[rgbIdx + 1]
                val hpB = rawRgb[rgbIdx + 2] - lowPass[rgbIdx + 2]

                val pRefY = TWO_PI * (carriers.refY.uCyclesPerPx * fx + carriers.refY.vCyclesPerPx * fy)
                val cosRY = cos(pRefY).toFloat()
                val sinRY = sin(pRefY).toFloat()

                mixedRefY[outIdx] = hpR * cosRY
                mixedRefY[outIdx + 1] = -hpR * sinRY
                mixedRefY[outIdx + 2] = hpG * cosRY
                mixedRefY[outIdx + 3] = -hpG * sinRY

                val pCb = TWO_PI * (carriers.cb.uCyclesPerPx * fx + carriers.cb.vCyclesPerPx * fy)
                val pCr = TWO_PI * (carriers.cr.uCyclesPerPx * fx + carriers.cr.vCyclesPerPx * fy)

                mixedCbCr[outIdx] = hpB * cos(pCb).toFloat()
                mixedCbCr[outIdx + 1] = -hpB * sin(pCb).toFloat()
                mixedCbCr[outIdx + 2] = hpB * cos(pCr).toFloat()
                mixedCbCr[outIdx + 3] = -hpB * sin(pCr).toFloat()
            }
        }

        val filteredRefY = PosterEncoder.separableGaussianBlurInterleaved(mixedRefY, width, height, channels = 4, sigma = sigmaY, inPlace = true)
        val filteredCbCr = PosterEncoder.separableGaussianBlurInterleaved(mixedCbCr, width, height, channels = 4, sigma = sigmaC, inPlace = true)

        val out = IntArray(count)
        val twoSwing = 2f * CarrierConfig.PHASE_SWING_RAD
        for (i in 0 until count) {
            val fIdx = i * 4
            val refRe = filteredRefY[fIdx]
            val refIm = filteredRefY[fIdx + 1]
            val yRe = filteredRefY[fIdx + 2]
            val yIm = filteredRefY[fIdx + 3]

            // zRel = zY * conj(zRef)
            val relRe = yRe * refRe + yIm * refIm
            val relIm = yIm * refRe - yRe * refIm
            val phiY = atan2(relIm, relRe)

            val refMag = hypot(refRe, refIm)
            val yMag = hypot(yRe, yIm)
            val signalGate = smoothStep(0.015f, 0.05f, min(refMag, yMag))

            val yRaw = (0.5f + (phiY / twoSwing) * gain).coerceIn(0f, 1f)
            val y = yRaw * signalGate

            val refNorm = max(refMag, 0.02f)
            val ampCb = (2f * hypot(filteredCbCr[fIdx], filteredCbCr[fIdx + 1]) / refNorm).coerceIn(0f, 1f)
            val ampCr = (2f * hypot(filteredCbCr[fIdx + 2], filteredCbCr[fIdx + 3]) / refNorm).coerceIn(0f, 1f)

            val cbD = ampCb - 0.5f
            val crD = ampCr - 0.5f
            val chromaGate = smoothStep(0f, 0.06f, y) * signalGate
            val cb = sign(cbD) * (2f * abs(cbD)).coerceIn(0f, 1f).pow(1f / 0.65f) * 0.5f * chromaGate
            val cr = sign(crD) * (2f * abs(crD)).coerceIn(0f, 1f).pow(1f / 0.65f) * 0.5f * chromaGate

            val r = (y + 1.402f * cr).coerceIn(0f, 1f)
            val g = (y - 0.344136f * cb - 0.714136f * cr).coerceIn(0f, 1f)
            val b = (y + 1.772f * cb).coerceIn(0f, 1f)

            val ri = (r * 255f).roundToInt().coerceIn(0, 255)
            val gi = (g * 255f).roundToInt().coerceIn(0, 255)
            val bi = (b * 255f).roundToInt().coerceIn(0, 255)
            out[i] = (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
        }
        return out
    }

    private fun smoothStep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}
