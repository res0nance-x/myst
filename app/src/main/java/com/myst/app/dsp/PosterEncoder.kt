package com.myst.app.dsp

import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * Pure-Kotlin Relative Color Phase encoder:
 * - Red (45 deg): constant-amplitude reference wave
 * - Green (45 deg): constant-amplitude Luminance (Y) phase-modulated (+/- 60 deg)
 * - Blue (105 deg & 165 deg at 1.4x period): Dolby-companded Cb and Cr chroma carriers
 * Encoded in linear light and converted to sRGB via LUT to prevent gamma brightness leakage.
 */
object PosterEncoder {

    private const val TWO_PI = 2.0 * PI
    private const val LUT_SIZE = 4096
    private const val LUT_MASK = LUT_SIZE - 1
    private const val COMPAND_C_EXP = 0.65f
    private const val PRE_EMPHASIS_GAIN = 0.20f
    private const val PRE_EMPHASIS_SIGMA = 2.0f

    private val COS_LUT = FloatArray(LUT_SIZE) { i ->
        cos(TWO_PI * i / LUT_SIZE).toFloat()
    }
    private val LINEAR_TO_SRGB_BYTE_LUT = IntArray(LUT_SIZE) { i ->
        val linear = i / (LUT_SIZE - 1).toDouble()
        (linear.pow(1.0 / 2.2) * 255.0).roundToInt().coerceIn(0, 255)
    }

    private fun linearToSrgbByte(linear: Float): Int {
        val idx = (linear.coerceIn(0f, 1f) * (LUT_SIZE - 1)).roundToInt().coerceIn(0, LUT_MASK)
        return LINEAR_TO_SRGB_BYTE_LUT[idx]
    }

    private fun compandChroma(c: Float): Float {
        val d = c.coerceIn(0f, 1f) - 0.5f
        val mag = (2f * abs(d)).coerceIn(0f, 1f)
        return (0.5f + sign(d) * mag.pow(COMPAND_C_EXP) * 0.5f).coerceIn(0f, 1f)
    }

    private fun fastCosTurns(turns: Double): Float {
        val idx = (turns * LUT_SIZE).toInt() and LUT_MASK
        return COS_LUT[idx]
    }

    fun separableGaussianBlurRgb(
        argb: IntArray,
        width: Int,
        height: Int,
        sigma: Float
    ): FloatArray {
        val out = FloatArray(width * height * 3)
        for (i in 0 until width * height) {
            val c = argb[i]
            val base = i * 3
            out[base] = ((c ushr 16) and 0xFF) / 255f
            out[base + 1] = ((c ushr 8) and 0xFF) / 255f
            out[base + 2] = (c and 0xFF) / 255f
        }
        if (sigma <= 0.1f) return out
        return separableGaussianBlurInterleaved(out, width, height, channels = 3, sigma = sigma, inPlace = true)
    }

    fun separableGaussianBlurInterleaved(
        src: FloatArray,
        width: Int,
        height: Int,
        channels: Int,
        sigma: Float,
        inPlace: Boolean = false
    ): FloatArray {
        if (sigma <= 0.1f) return if (inPlace) src else src.copyOf()
        if (sigma > 2.5f) {
            return fastBoxBlur3Pass(src, width, height, channels, sigma, inPlace)
        }
        val radius = max(1, ceil(sigma * 2.8f).toInt())
        val kernel = FloatArray(radius * 2 + 1)
        var sum = 0f
        val invTwoSigmaSq = 1f / (2f * sigma * sigma)
        for (k in -radius..radius) {
            val w = exp(-(k * k) * invTwoSigmaSq)
            kernel[k + radius] = w
            sum += w
        }
        for (i in kernel.indices) {
            kernel[i] /= sum
        }

        val temp = FloatArray(width * height * channels)
        val dst = if (inPlace) src else FloatArray(width * height * channels)

        for (y in 0 until height) {
            val rowOffset = y * width
            for (x in 0 until width) {
                val outBase = (rowOffset + x) * channels
                for (c in 0 until channels) {
                    var acc = 0f
                    for (k in -radius..radius) {
                        val sx = (x + k).coerceIn(0, width - 1)
                        acc += src[(rowOffset + sx) * channels + c] * kernel[k + radius]
                    }
                    temp[outBase + c] = acc
                }
            }
        }

        for (y in 0 until height) {
            for (x in 0 until width) {
                val outBase = (y * width + x) * channels
                for (c in 0 until channels) {
                    var acc = 0f
                    for (k in -radius..radius) {
                        val sy = (y + k).coerceIn(0, height - 1)
                        acc += temp[(sy * width + x) * channels + c] * kernel[k + radius]
                    }
                    dst[outBase + c] = acc
                }
            }
        }

        return dst
    }

    private fun fastBoxBlur3Pass(
        src: FloatArray,
        width: Int,
        height: Int,
        channels: Int,
        sigma: Float,
        inPlace: Boolean
    ): FloatArray {
        val radius = max(1, (sigma - 0.5f).roundToInt())
        val invWindow = 1f / (2 * radius + 1)
        val bufA = if (inPlace) src else src.copyOf()
        val bufB = FloatArray(src.size)
        val acc = FloatArray(channels)

        repeat(3) {
            for (y in 0 until height) {
                val rowOffset = y * width
                acc.fill(0f)
                for (k in -radius..radius) {
                    val sx = k.coerceIn(0, width - 1)
                    val base = (rowOffset + sx) * channels
                    for (c in 0 until channels) {
                        acc[c] += bufA[base + c]
                    }
                }
                for (x in 0 until width) {
                    val outBase = (rowOffset + x) * channels
                    for (c in 0 until channels) {
                        bufB[outBase + c] = acc[c] * invWindow
                    }
                    val leftX = (x - radius).coerceIn(0, width - 1)
                    val rightX = (x + radius + 1).coerceIn(0, width - 1)
                    val leftBase = (rowOffset + leftX) * channels
                    val rightBase = (rowOffset + rightX) * channels
                    for (c in 0 until channels) {
                        acc[c] += bufA[rightBase + c] - bufA[leftBase + c]
                    }
                }
            }

            for (x in 0 until width) {
                acc.fill(0f)
                for (k in -radius..radius) {
                    val sy = k.coerceIn(0, height - 1)
                    val base = (sy * width + x) * channels
                    for (c in 0 until channels) {
                        acc[c] += bufB[base + c]
                    }
                }
                for (y in 0 until height) {
                    val outBase = (y * width + x) * channels
                    for (c in 0 until channels) {
                        bufA[outBase + c] = acc[c] * invWindow
                    }
                    val topY = (y - radius).coerceIn(0, height - 1)
                    val botY = (y + radius + 1).coerceIn(0, height - 1)
                    val topBase = (topY * width + x) * channels
                    val botBase = (botY * width + x) * channels
                    for (c in 0 until channels) {
                        acc[c] += bufB[botBase + c] - bufB[topBase + c]
                    }
                }
            }
        }
        return bufA
    }

    fun bandHeightFor(width: Int): Int = (1_250_000 / width.coerceAtLeast(1)).coerceIn(64, 256)

    fun bandCountFor(width: Int, height: Int): Int {
        val bh = bandHeightFor(width)
        return ((height + bh - 1) / bh).coerceAtLeast(1)
    }

    fun encode(
        hiddenArgb: IntArray,
        width: Int,
        height: Int,
        params: EncodeParams = EncodeParams()
    ): IntArray {
        val out = IntArray(width * height)
        encodeStrips(
            hiddenArgb = hiddenArgb,
            width = width,
            height = height,
            params = params
        ) { yStart, bandH, bandArgb ->
            System.arraycopy(bandArgb, 0, out, yStart * width, bandH * width)
        }
        return out
    }

    fun encodeStrips(
        hiddenArgb: IntArray,
        width: Int,
        height: Int,
        params: EncodeParams = EncodeParams(),
        onBandEncoded: (yStart: Int, bandHeight: Int, bandArgb: IntArray) -> Unit
    ) {
        val pixelCount = width * height
        require(hiddenArgb.size == pixelCount) { "hiddenArgb size must equal width * height" }

        val amp = params.carrierStrength.coerceIn(0.05f, 0.49f)
        val periodY = params.carrierPeriodPx.coerceAtLeast(3f)
        val periodC = periodY * CarrierConfig.CHROMA_PERIOD_SCALE
        val kRefY = CarrierConfig.carrierVectorForAngle(periodY, CarrierConfig.ANGLE_REF_Y_DEG)
        val kCb = CarrierConfig.carrierVectorForAngle(periodC, CarrierConfig.ANGLE_CB_DEG)
        val kCr = CarrierConfig.carrierVectorForAngle(periodC, CarrierConfig.ANGLE_CR_DEG)

        val effectiveBlurSigma = max(params.hiddenBlurSigma, PRE_EMPHASIS_SIGMA)
        val pad = max(1, ceil(effectiveBlurSigma * 2.8f).toInt())
        val bandHeight = bandHeightFor(width)
        val numBands = bandCountFor(width, height)

        val workers = if (pixelCount > 10_000_000) 2 else Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
        val pool = Executors.newFixedThreadPool(workers)

        try {
            val futures = ArrayList<Future<*>>(numBands)
            for (bandIdx in 0 until numBands) {
                futures.add(pool.submit {
                    val yStart = bandIdx * bandHeight
                    val yEnd = min(height, yStart + bandHeight)
                    val outBandH = yEnd - yStart
                    val srcStart = max(0, yStart - pad)
                    val srcEnd = min(height, yEnd + pad)
                    val sliceH = srcEnd - srcStart
                    val sliceCount = width * sliceH

                    val hiddenSlice = IntArray(sliceCount)
                    System.arraycopy(hiddenArgb, srcStart * width, hiddenSlice, 0, sliceCount)
                    val hiddenRgb = separableGaussianBlurRgb(hiddenSlice, width, sliceH, params.hiddenBlurSigma)

                    // Convert RGB -> YCbCr; mild luminance edge pre-emphasis; companded CbCr
                    val yPlane = FloatArray(sliceCount)
                    for (i in 0 until sliceCount) {
                        val base = i * 3
                        val r = hiddenRgb[base]
                        val g = hiddenRgb[base + 1]
                        val b = hiddenRgb[base + 2]
                        yPlane[i] = (0.299f * r + 0.587f * g + 0.114f * b).coerceIn(0f, 1f)
                    }
                    val ySmooth = separableGaussianBlurInterleaved(
                        yPlane,
                        width,
                        sliceH,
                        channels = 1,
                        sigma = PRE_EMPHASIS_SIGMA,
                        inPlace = false
                    )
                    for (i in 0 until sliceCount) {
                        val base = i * 3
                        val r = hiddenRgb[base]
                        val g = hiddenRgb[base + 1]
                        val b = hiddenRgb[base + 2]
                        val yEmph = (yPlane[i] + PRE_EMPHASIS_GAIN * (yPlane[i] - ySmooth[i])).coerceIn(0f, 1f)
                        val cb = (0.5f - 0.168736f * r - 0.331264f * g + 0.5f * b).coerceIn(0f, 1f)
                        val cr = (0.5f + 0.5f * r - 0.418688f * g - 0.081312f * b).coerceIn(0f, 1f)

                        hiddenRgb[base] = compandChroma(cb)
                        hiddenRgb[base + 1] = yEmph
                        hiddenRgb[base + 2] = compandChroma(cr)
                    }

                    val bandOut = IntArray(outBandH * width)
                    val localOffsetY = yStart - srcStart

                    for (localBandY in 0 until outBandH) {
                        val y = yStart + localBandY
                        val fy = y.toDouble()
                        val localY = localBandY + localOffsetY
                        val outRowOffset = localBandY * width
                        val sliceRowOffset = localY * width

                        val vyRefY = kRefY.vCyclesPerPx * fy
                        val vyCb = kCb.vCyclesPerPx * fy
                        val vyCr = kCr.vCyclesPerPx * fy

                        for (x in 0 until width) {
                            val fx = x.toDouble()
                            val baseIdx = (sliceRowOffset + x) * 3

                            val cbComp = hiddenRgb[baseIdx]
                            val yVal = hiddenRgb[baseIdx + 1]
                            val crComp = hiddenRgb[baseIdx + 2]

                            val turnsRefY = kRefY.uCyclesPerPx * fx + vyRefY
                            val phiTurns = (2.0 * yVal - 1.0) * CarrierConfig.PHASE_SWING_TURNS

                            val rLin = (0.5f + amp * fastCosTurns(turnsRefY)).coerceIn(0f, 1f)
                            val gLin = (0.5f + amp * fastCosTurns(turnsRefY + phiTurns)).coerceIn(0f, 1f)

                            val cCb = fastCosTurns(kCb.uCyclesPerPx * fx + vyCb)
                            val cCr = fastCosTurns(kCr.uCyclesPerPx * fx + vyCr)
                            val bLin = (0.5f + (0.5f * amp) * cbComp * cCb + (0.5f * amp) * crComp * cCr).coerceIn(0f, 1f)

                            val rByte = linearToSrgbByte(rLin)
                            val gByte = linearToSrgbByte(gLin)
                            val bByte = linearToSrgbByte(bLin)
                            bandOut[outRowOffset + x] = (0xFF shl 24) or (rByte shl 16) or (gByte shl 8) or bByte
                        }
                    }

                    onBandEncoded(yStart, outBandH, bandOut)
                })
            }
            for (f in futures) {
                f.get()
            }
        } finally {
            pool.shutdown()
        }
    }
}
