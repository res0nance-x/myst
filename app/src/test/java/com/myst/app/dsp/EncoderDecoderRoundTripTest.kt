package com.myst.app.dsp

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class EncoderDecoderRoundTripTest {

    @Test
    fun `relative color phase round trip recovers RGB cleanly`() {
        val size = 256
        val hidden = SamplePatterns.generateHidden(SamplePatterns.HiddenPreset.NEON_SHAPES, size, size)
        val params = EncodeParams(
            carrierPeriodPx = 10f,
            carrierStrength = 0.45f
        )
        val encoded = PosterEncoder.encode(hidden, size, size, params)

        val patch = cropCenter(encoded, size, size, 128)
        val tracking = CarrierTracker.analyzePatch(patch, size = 128, generateSpectrumArgb = true)

        assertTrue("Expected carrier lock, got conf=${tracking.carriers.confidence}", tracking.carriers.isLocked)
        assertTrue(
            "Period error too high: ${tracking.carriers.detectedPeriodPx}",
            abs(tracking.carriers.detectedPeriodPx - 10f) <= 0.30f
        )
        assertTrue(
            "Rotation error too high: ${tracking.carriers.detectedRotationDeg}",
            abs(tracking.carriers.detectedRotationDeg) <= 1.5f
        )
        assertTrue("Spectrum HUD should be generated", tracking.spectrumArgb?.size == 128 * 128)

        val decoded = CpuLockInDemodulator.demodulate(encoded, size, size, tracking.carriers, gain = 1.0f)
        val refSmoothed = PosterEncoder.separableGaussianBlurRgb(hidden, size, size, sigma = 6.0f)
        val decFloats = argbToRgbFloats(decoded)

        for (ch in 0..2) {
            val corr = pearsonCorrelation(refSmoothed, decFloats, ch, margin = 28, width = size, height = size)
            assertTrue("Channel $ch correlation too low: $corr", corr > 0.90f)
        }
    }

    @Test
    fun `constant-amplitude phase encoding keeps Green high-pass energy flat across dark and bright regions`() {
        val size = 256
        val hidden = SamplePatterns.generateHidden(SamplePatterns.HiddenPreset.NEON_SHAPES, size, size)
        val params = EncodeParams(carrierPeriodPx = 10f, carrierStrength = 0.45f)
        val encoded = PosterEncoder.encode(hidden, size, size, params)

        val encLinear = argbToLinearRgbFloats(encoded)
        val encLowPass = PosterEncoder.separableGaussianBlurInterleaved(encLinear, size, size, 3, sigma = 6.0f)
        var darkSumSq = 0.0
        var darkCount = 0
        var brightSumSq = 0.0
        var brightCount = 0

        for (y in 28 until size - 28) {
            for (x in 28 until size - 28) {
                val idx = y * size + x
                val c = hidden[idx]
                val r = ((c ushr 16) and 0xFF) / 255f
                val g = ((c ushr 8) and 0xFF) / 255f
                val b = (c and 0xFF) / 255f
                val lum = 0.299f * r + 0.587f * g + 0.114f * b
                val hpG = encLinear[idx * 3 + 1] - encLowPass[idx * 3 + 1]
                if (lum < 0.12f) {
                    darkSumSq += hpG * hpG
                    darkCount++
                } else if (lum > 0.75f) {
                    brightSumSq += hpG * hpG
                    brightCount++
                }
            }
        }
        val darkRms = sqrt(darkSumSq / darkCount.coerceAtLeast(1))
        val brightRms = sqrt(brightSumSq / brightCount.coerceAtLeast(1))
        val ratio = darkRms / brightRms.coerceAtLeast(1e-6)
        assertTrue(
            "Phase Y should have equal Green contrast in dark and bright areas (dark=$darkRms, bright=$brightRms, ratio=$ratio)",
            ratio in 0.90..1.10
        )
    }

    @Test
    fun `relative color phase is shift-invariant when camera pans by fractional cycle`() {
        val fullSize = 320
        val cropSize = 256
        val hidden = SamplePatterns.generateHidden(SamplePatterns.HiddenPreset.NEON_SHAPES, fullSize, fullSize)
        val encoded = PosterEncoder.encode(hidden, fullSize, fullSize, EncodeParams(carrierPeriodPx = 10f))

        // Shift crop by (5, 7) pixels (about half a carrier cycle!)
        val shiftX = 32 + 5
        val shiftY = 32 + 7
        val shiftedEncoded = IntArray(cropSize * cropSize)
        val shiftedHidden = IntArray(cropSize * cropSize)
        for (y in 0 until cropSize) {
            System.arraycopy(encoded, (shiftY + y) * fullSize + shiftX, shiftedEncoded, y * cropSize, cropSize)
            System.arraycopy(hidden, (shiftY + y) * fullSize + shiftX, shiftedHidden, y * cropSize, cropSize)
        }

        val patch = cropCenter(shiftedEncoded, cropSize, cropSize, 128)
        val tracking = CarrierTracker.analyzePatch(patch, size = 128)
        assertTrue("Expected lock on shifted image", tracking.carriers.isLocked)

        val decoded = CpuLockInDemodulator.demodulate(shiftedEncoded, cropSize, cropSize, tracking.carriers, gain = 1.0f)
        val refSmoothed = PosterEncoder.separableGaussianBlurRgb(shiftedHidden, cropSize, cropSize, sigma = 6.0f)
        val decFloats = argbToRgbFloats(decoded)

        for (ch in 0..2) {
            val corr = pearsonCorrelation(refSmoothed, decFloats, ch, margin = 28, width = cropSize, height = cropSize)
            assertTrue("Shifted channel $ch correlation too low: $corr", corr > 0.90f)
        }
    }

    @Test
    fun `tracker locks onto rotated phase poster patch`() {
        val size = 256
        val hidden = SamplePatterns.generateHidden(SamplePatterns.HiddenPreset.COLOR_CHECKER, size, size)
        val encoded = PosterEncoder.encode(hidden, size, size, EncodeParams(carrierPeriodPx = 9f))

        val targetRotationDeg = 18.0f
        val rotatedPatch = rotateCenterCrop(encoded, size, size, cropSize = 128, angleDeg = targetRotationDeg)
        val tracking = CarrierTracker.analyzePatch(rotatedPatch, size = 128)

        assertTrue("Expected lock on rotated patch, conf=${tracking.carriers.confidence}", tracking.carriers.isLocked)
        assertTrue(
            "Expected rotation ~$targetRotationDeg deg, got ${tracking.carriers.detectedRotationDeg}",
            abs(tracking.carriers.detectedRotationDeg - targetRotationDeg) <= 2.5f
        )
        assertTrue(
            "Expected period ~9 px, got ${tracking.carriers.detectedPeriodPx}",
            abs(tracking.carriers.detectedPeriodPx - 9f) <= 0.4f
        )
    }

    @Test
    fun `strip based encoding across boundary decodes seamlessly`() {
        val width = 192
        val height = 600
        val hidden = SamplePatterns.generateHidden(SamplePatterns.HiddenPreset.NEON_SHAPES, width, height)
        val encoded = PosterEncoder.encode(hidden, width, height, EncodeParams(carrierPeriodPx = 10f))

        val startX = (width - 128) / 2
        val startY = 256 - 64
        val patch = IntArray(128 * 128)
        for (y in 0 until 128) {
            System.arraycopy(encoded, (startY + y) * width + startX, patch, y * 128, 128)
        }
        val tracking = CarrierTracker.analyzePatch(patch, size = 128)
        assertTrue("Expected lock across strip boundary, conf=${tracking.carriers.confidence}", tracking.carriers.isLocked)

        val decoded = CpuLockInDemodulator.demodulate(encoded, width, height, tracking.carriers, gain = 1.0f)
        val refSmoothed = PosterEncoder.separableGaussianBlurRgb(hidden, width, height, sigma = 6.0f)
        val decFloats = argbToRgbFloats(decoded)
        for (ch in 0..2) {
            val corr = pearsonCorrelation(refSmoothed, decFloats, ch, margin = 28, width = width, height = height)
            assertTrue("Strip-encoded channel $ch correlation too low: $corr", corr > 0.90f)
        }
    }

    @Test
    fun `256x256 tracker locks cleanly on coarse screen resolution carrier period`() {
        val size = 320
        val hidden = SamplePatterns.generateHidden(SamplePatterns.HiddenPreset.SPECTRAL_RINGS, size, size)
        val encoded = PosterEncoder.encode(hidden, size, size, EncodeParams(carrierPeriodPx = 18f))
        val patch = cropCenter(encoded, size, size, 256)
        val tracking = CarrierTracker.analyzePatch(patch, size = 256, maxPeriodPx = 36.0f)

        assertTrue("Expected lock at 256x256, conf=${tracking.carriers.confidence}", tracking.carriers.isLocked)
        assertTrue(
            "Expected period ~18 px, got ${tracking.carriers.detectedPeriodPx}",
            abs(tracking.carriers.detectedPeriodPx - 18f) <= 0.4f
        )
    }

    @Test
    fun `sensor rotation compensation across 0, 90, 180, and 270 degrees decodes landscape poster cleanly`() {
        val uprightW = 320
        val uprightH = 200
        val hidden = SamplePatterns.generateHidden(SamplePatterns.HiddenPreset.NEON_SHAPES, uprightW, uprightH)
        val encoded = PosterEncoder.encode(hidden, uprightW, uprightH, EncodeParams(carrierPeriodPx = 10f))

        for (rotDeg in listOf(0, 90, 180, 270)) {
            val rawW = if (rotDeg == 90 || rotDeg == 270) uprightH else uprightW
            val rawH = if (rotDeg == 90 || rotDeg == 270) uprightW else uprightH
            val rawBuffer = IntArray(rawW * rawH)

            // Inverse of CameraPipeline/Shader rotation: scatter upright image into simulated sensor buffer
            for (uy in 0 until uprightH) {
                for (ux in 0 until uprightW) {
                    val sx: Int
                    val sy: Int
                    when (rotDeg) {
                        90 -> {
                            sx = uy
                            sy = rawH - 1 - ux
                        }
                        180 -> {
                            sx = rawW - 1 - ux
                            sy = rawH - 1 - uy
                        }
                        270 -> {
                            sx = rawW - 1 - uy
                            sy = ux
                        }
                        else -> {
                            sx = ux
                            sy = uy
                        }
                    }
                    rawBuffer[sy * rawW + sx] = encoded[uy * uprightW + ux]
                }
            }

            // Recover full upright image and 128x128 center patch via exact CameraPipeline rotation rules
            val recoveredUpright = IntArray(uprightW * uprightH)
            for (uy in 0 until uprightH) {
                for (ux in 0 until uprightW) {
                    val sx = when (rotDeg) {
                        90 -> uy
                        180 -> rawW - 1 - ux
                        270 -> rawW - 1 - uy
                        else -> ux
                    }
                    val sy = when (rotDeg) {
                        90 -> rawH - 1 - ux
                        180 -> rawH - 1 - uy
                        270 -> ux
                        else -> uy
                    }
                    recoveredUpright[uy * uprightW + ux] = rawBuffer[sy * rawW + sx]
                }
            }

            val patchSize = 128
            val rawStartX = (rawW - patchSize) / 2
            val rawStartY = (rawH - patchSize) / 2
            val uprightPatch = IntArray(patchSize * patchSize)
            for (uy in 0 until patchSize) {
                for (ux in 0 until patchSize) {
                    val psx = when (rotDeg) {
                        90 -> uy
                        180 -> patchSize - 1 - ux
                        270 -> patchSize - 1 - uy
                        else -> ux
                    }
                    val psy = when (rotDeg) {
                        90 -> patchSize - 1 - ux
                        180 -> patchSize - 1 - uy
                        270 -> ux
                        else -> uy
                    }
                    uprightPatch[uy * patchSize + ux] = rawBuffer[(rawStartY + psy) * rawW + (rawStartX + psx)]
                }
            }

            val tracking = CarrierTracker.analyzePatch(uprightPatch, size = patchSize)
            assertTrue("Expected lock at rot=$rotDeg, conf=${tracking.carriers.confidence}", tracking.carriers.isLocked)
            assertTrue(
                "Rotation error too high at rot=$rotDeg: ${tracking.carriers.detectedRotationDeg}",
                abs(tracking.carriers.detectedRotationDeg) <= 1.5f
            )

            val decoded = CpuLockInDemodulator.demodulate(recoveredUpright, uprightW, uprightH, tracking.carriers, gain = 1.0f)
            val refSmoothed = PosterEncoder.separableGaussianBlurRgb(hidden, uprightW, uprightH, sigma = 6.0f)
            val decFloats = argbToRgbFloats(decoded)
            for (ch in 0..2) {
                val corr = pearsonCorrelation(refSmoothed, decFloats, ch, margin = 28, width = uprightW, height = uprightH)
                assertTrue("Sensor rot=$rotDeg channel $ch correlation too low: $corr", corr > 0.90f)
            }
        }
    }

    @Test
    fun `90 degree rotated poster decodes all RGB channels accurately without channel swap or inversion`() {
        val fullSize = 320
        val cropSize = 256
        val hidden = SamplePatterns.generateHidden(SamplePatterns.HiddenPreset.COLOR_CHECKER, fullSize, fullSize)
        val encoded = PosterEncoder.encode(hidden, fullSize, fullSize, EncodeParams(carrierPeriodPx = 9f))

        val rotEncoded = rotateCenterCrop(encoded, fullSize, fullSize, cropSize, angleDeg = 90f)
        val rotHidden = rotateCenterCrop(hidden, fullSize, fullSize, cropSize, angleDeg = 90f)

        val patch = cropCenter(rotEncoded, cropSize, cropSize, 128)
        val tracking = CarrierTracker.analyzePatch(patch, size = 128)
        assertTrue("Expected lock at +90 deg, conf=${tracking.carriers.confidence}", tracking.carriers.isLocked)
        assertTrue(
            "Expected detected rotation ~90 deg, got ${tracking.carriers.detectedRotationDeg}",
            abs(tracking.carriers.detectedRotationDeg - 90f) <= 2.5f
        )

        val decoded = CpuLockInDemodulator.demodulate(rotEncoded, cropSize, cropSize, tracking.carriers, gain = 1.0f)
        val refSmoothed = PosterEncoder.separableGaussianBlurRgb(rotHidden, cropSize, cropSize, sigma = 6.0f)
        val decFloats = argbToRgbFloats(decoded)
        for (ch in 0..2) {
            val corr = pearsonCorrelation(refSmoothed, decFloats, ch, margin = 28, width = cropSize, height = cropSize)
            assertTrue("Rotated +90 deg channel $ch correlation too low: $corr", corr > 0.90f)
        }
    }

    @Test
    fun `continuous rotation tracking unwraps smoothly across 90 degree boundary without luminance inversion`() {
        val fullSize = 320
        val cropSize = 256
        val hidden = SamplePatterns.generateHidden(SamplePatterns.HiddenPreset.COLOR_CHECKER, fullSize, fullSize)
        val encoded = PosterEncoder.encode(hidden, fullSize, fullSize, EncodeParams(carrierPeriodPx = 9f))

        for (angles in listOf(listOf(80f, 95f, 110f), listOf(-80f, -95f, -110f))) {
            var prevRot: Float? = null
            var lastCarriers: TrackedCarriers? = null
            var lastRotEncoded = IntArray(0)
            var lastRotHidden = IntArray(0)

            for (angle in angles) {
                lastRotEncoded = rotateCenterCrop(encoded, fullSize, fullSize, cropSize, angleDeg = angle)
                lastRotHidden = rotateCenterCrop(hidden, fullSize, fullSize, cropSize, angleDeg = angle)
                val patch = cropCenter(lastRotEncoded, cropSize, cropSize, 128)
                val tracking = CarrierTracker.analyzePatch(patch, size = 128, previousRotationDeg = prevRot)
                assertTrue("Expected lock at angle=$angle deg, conf=${tracking.carriers.confidence}", tracking.carriers.isLocked)
                assertTrue(
                    "Expected unwrapped rotation ~$angle deg, got ${tracking.carriers.detectedRotationDeg}",
                    abs(tracking.carriers.detectedRotationDeg - angle) <= 3.5f
                )
                prevRot = tracking.carriers.detectedRotationDeg
                lastCarriers = tracking.carriers
            }

            val decoded = CpuLockInDemodulator.demodulate(lastRotEncoded, cropSize, cropSize, lastCarriers!!, gain = 1.0f)
            val refSmoothed = PosterEncoder.separableGaussianBlurRgb(lastRotHidden, cropSize, cropSize, sigma = 6.0f)
            val decFloats = argbToRgbFloats(decoded)
            for (ch in 0..2) {
                val corr = pearsonCorrelation(refSmoothed, decFloats, ch, margin = 28, width = cropSize, height = cropSize)
                assertTrue("Continuous rotation end=${angles.last()} channel $ch correlation too low: $corr", corr > 0.85f)
            }
        }
    }

    private fun cropCenter(src: IntArray, width: Int, height: Int, cropSize: Int): IntArray {
        val startX = (width - cropSize) / 2
        val startY = (height - cropSize) / 2
        val out = IntArray(cropSize * cropSize)
        for (y in 0 until cropSize) {
            System.arraycopy(src, (startY + y) * width + startX, out, y * cropSize, cropSize)
        }
        return out
    }

    private fun rotateCenterCrop(
        src: IntArray,
        width: Int,
        height: Int,
        cropSize: Int,
        angleDeg: Float
    ): IntArray {
        val out = IntArray(cropSize * cropSize)
        val rad = -angleDeg * PI / 180.0
        val cosA = cos(rad)
        val sinA = sin(rad)
        val cx = width * 0.5
        val cy = height * 0.5
        val half = cropSize * 0.5

        for (y in 0 until cropSize) {
            val dy = y - half
            for (x in 0 until cropSize) {
                val dx = x - half
                val sx = (cx + dx * cosA - dy * sinA).toFloat()
                val sy = (cy + dx * sinA + dy * cosA).toFloat()
                out[y * cropSize + x] = sampleBilinear(src, width, height, sx, sy)
            }
        }
        return out
    }

    private fun sampleBilinear(src: IntArray, width: Int, height: Int, fx: Float, fy: Float): Int {
        val x0 = fx.toInt().coerceIn(0, width - 2)
        val y0 = fy.toInt().coerceIn(0, height - 2)
        val tx = (fx - x0).coerceIn(0f, 1f)
        val ty = (fy - y0).coerceIn(0f, 1f)

        val c00 = src[y0 * width + x0]
        val c10 = src[y0 * width + x0 + 1]
        val c01 = src[(y0 + 1) * width + x0]
        val c11 = src[(y0 + 1) * width + x0 + 1]

        fun lerpCh(shift: Int): Int {
            val v00 = (c00 ushr shift) and 0xFF
            val v10 = (c10 ushr shift) and 0xFF
            val v01 = (c01 ushr shift) and 0xFF
            val v11 = (c11 ushr shift) and 0xFF
            val top = v00 + (v10 - v00) * tx
            val bot = v01 + (v11 - v01) * tx
            return (top + (bot - top) * ty).roundToInt().coerceIn(0, 255)
        }
        return (0xFF shl 24) or (lerpCh(16) shl 16) or (lerpCh(8) shl 8) or lerpCh(0)
    }

    private fun argbToRgbFloats(argb: IntArray): FloatArray {
        val out = FloatArray(argb.size * 3)
        for (i in argb.indices) {
            val c = argb[i]
            val b = i * 3
            out[b] = ((c ushr 16) and 0xFF) / 255f
            out[b + 1] = ((c ushr 8) and 0xFF) / 255f
            out[b + 2] = (c and 0xFF) / 255f
        }
        return out
    }

    private fun argbToLinearRgbFloats(argb: IntArray): FloatArray {
        val out = FloatArray(argb.size * 3)
        for (i in argb.indices) {
            val c = argb[i]
            val b = i * 3
            out[b] = (((c ushr 16) and 0xFF) / 255f).pow(2.2f)
            out[b + 1] = (((c ushr 8) and 0xFF) / 255f).pow(2.2f)
            out[b + 2] = ((c and 0xFF) / 255f).pow(2.2f)
        }
        return out
    }

    private fun pearsonCorrelation(
        a: FloatArray,
        b: FloatArray,
        channel: Int,
        margin: Int,
        width: Int,
        height: Int
    ): Float {
        var sumA = 0.0
        var sumB = 0.0
        var count = 0
        for (y in margin until height - margin) {
            for (x in margin until width - margin) {
                val idx = (y * width + x) * 3 + channel
                sumA += a[idx]
                sumB += b[idx]
                count++
            }
        }
        val meanA = sumA / count
        val meanB = sumB / count
        var num = 0.0
        var denA = 0.0
        var denB = 0.0
        for (y in margin until height - margin) {
            for (x in margin until width - margin) {
                val idx = (y * width + x) * 3 + channel
                val da = a[idx] - meanA
                val db = b[idx] - meanB
                num += da * db
                denA += da * da
                denB += db * db
            }
        }
        val denom = sqrt(denA * denB)
        return if (denom > 1e-9) (num / denom).toFloat() else 0f
    }
}
