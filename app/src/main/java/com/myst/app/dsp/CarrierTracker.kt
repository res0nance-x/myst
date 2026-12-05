package com.myst.app.dsp

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Finds the 45 deg shared Ref/Y carrier (on Red & Green) and 105/165 deg Cb/Cr carriers (on Blue)
 * inside a square image patch using a windowed 2D FFT.
 */
object CarrierTracker {

    data class TrackingResult(
        val carriers: TrackedCarriers,
        val spectrumArgb: IntArray? = null
    )

    private class ScratchWorkspace(size: Int) {
        private val n = size * size
        val reRG = FloatArray(n)
        val imRG = FloatArray(n)
        val reB = FloatArray(n)
        val imB = FloatArray(n)
        val magR = FloatArray(n)
        val magG = FloatArray(n)
        val magB = FloatArray(n)
        val ringSums = FloatArray(size / 2)
        val ringCounts = IntArray(size / 2)
    }

    private val windowCache = HashMap<Int, FloatArray>()
    private val ringLutCache = HashMap<Int, IntArray>()
    private val scratchLocal = ThreadLocal.withInitial { HashMap<Int, ScratchWorkspace>() }

    private const val COARSE_ROT_COUNT = 90 // -88..+90 step 2 deg
    private val coarseRotDeg = FloatArray(COARSE_ROT_COUNT) { i -> -88f + i * 2f }
    private val coarseCosRefY = FloatArray(COARSE_ROT_COUNT) { i ->
        cos((CarrierConfig.ANGLE_REF_Y_DEG + coarseRotDeg[i]) * PI / 180.0).toFloat()
    }
    private val coarseSinRefY = FloatArray(COARSE_ROT_COUNT) { i ->
        sin((CarrierConfig.ANGLE_REF_Y_DEG + coarseRotDeg[i]) * PI / 180.0).toFloat()
    }
    private val coarseCosCb = FloatArray(COARSE_ROT_COUNT) { i ->
        cos((CarrierConfig.ANGLE_CB_DEG + coarseRotDeg[i]) * PI / 180.0).toFloat()
    }
    private val coarseSinCb = FloatArray(COARSE_ROT_COUNT) { i ->
        sin((CarrierConfig.ANGLE_CB_DEG + coarseRotDeg[i]) * PI / 180.0).toFloat()
    }
    private val coarseCosCr = FloatArray(COARSE_ROT_COUNT) { i ->
        cos((CarrierConfig.ANGLE_CR_DEG + coarseRotDeg[i]) * PI / 180.0).toFloat()
    }
    private val coarseSinCr = FloatArray(COARSE_ROT_COUNT) { i ->
        sin((CarrierConfig.ANGLE_CR_DEG + coarseRotDeg[i]) * PI / 180.0).toFloat()
    }

    @Synchronized
    private fun getHannWindow(size: Int): FloatArray {
        return windowCache.getOrPut(size) { Fft2D.createHannWindow2d(size) }
    }

    @Synchronized
    private fun getRingLut(size: Int): IntArray {
        return ringLutCache.getOrPut(size) {
            val half = size / 2
            IntArray(size * size) { idx ->
                val x = idx % size
                val y = idx / size
                val dx = (x - half).toFloat()
                val dy = (y - half).toFloat()
                val r = sqrt(dx * dx + dy * dy).roundToInt()
                if (r in 1 until half) r else -1
            }
        }
    }

    private fun getScratch(size: Int): ScratchWorkspace {
        val map = scratchLocal.get()!!
        return map.getOrPut(size) { ScratchWorkspace(size) }
    }

    fun analyzePatch(
        patchArgb: IntArray,
        size: Int = 128,
        minPeriodPx: Float = 3.0f,
        maxPeriodPx: Float = 36.0f,
        generateSpectrumArgb: Boolean = false,
        previousRotationDeg: Float? = null,
        previousPeriodPx: Float? = null
    ): TrackingResult {
        require(size > 0 && (size and (size - 1)) == 0) { "Patch size must be power of 2" }
        require(patchArgb.size == size * size) { "Expected ${size * size} pixels, got ${patchArgb.size}" }

        val n = size * size
        val window = getHannWindow(size)
        val ringLut = getRingLut(size)
        val ws = getScratch(size)

        val reRG = ws.reRG
        val imRG = ws.imRG
        val reB = ws.reB
        val imB = ws.imB

        var meanR = 0.0
        var meanG = 0.0
        var meanB = 0.0
        for (i in 0 until n) {
            val c = patchArgb[i]
            val r = ((c ushr 16) and 0xFF) * (1f / 255f)
            val g = ((c ushr 8) and 0xFF) * (1f / 255f)
            val b = (c and 0xFF) * (1f / 255f)
            reRG[i] = r
            imRG[i] = g
            reB[i] = b
            meanR += r
            meanG += g
            meanB += b
        }
        val mR = (meanR / n).toFloat()
        val mG = (meanG / n).toFloat()
        val mB = (meanB / n).toFloat()

        for (i in 0 until n) {
            val w = window[i]
            reRG[i] = (reRG[i] - mR) * w
            imRG[i] = (imRG[i] - mG) * w
            reB[i] = (reB[i] - mB) * w
            imB[i] = 0f
        }

        // Pack real R and G into one complex 2D FFT, plus one 2D FFT for B (2 FFTs total instead of 3)
        Fft2D.fft2d(reRG, imRG, size, inverse = false)
        Fft2D.fft2d(reB, imB, size, inverse = false)

        val magR = ws.magR
        val magG = ws.magG
        val magB = ws.magB
        unpackShiftedPowerSpectrumRG(reRG, imRG, magR, magG, size)
        shiftedPowerSpectrum(reB, imB, magB, size)

        val half = size / 2
        val minRadius = max(3.5f * CarrierConfig.CHROMA_PERIOD_SCALE, size / maxPeriodPx)
        val maxRadius = min(half - 3f, size / minPeriodPx)

        val ringBaselineR = computeRingBaseline(magR, ringLut, size, half, ws.ringSums, ws.ringCounts)
        val ringBaselineG = computeRingBaseline(magG, ringLut, size, half, ws.ringSums, ws.ringCounts)
        val ringBaselineB = computeRingBaseline(magB, ringLut, size, half, ws.ringSums, ws.ringCounts)

        val floorR = (ringBaselineR.drop(4).average().toFloat() * 0.25f).coerceAtLeast(1e-6f)
        val floorG = (ringBaselineG.drop(4).average().toFloat() * 0.25f).coerceAtLeast(1e-6f)
        val floorB = (ringBaselineB.drop(4).average().toFloat() * 0.25f).coerceAtLeast(1e-6f)

        var bestRadius = (minRadius + maxRadius) * 0.5f
        var bestRotDeg = 0f

        // Fast local search when locked on previous frame; fall back to full 180-deg sweep if confidence is low
        var usedLocalLock = false
        if (previousRotationDeg != null && previousPeriodPx != null && previousPeriodPx in minPeriodPx..maxPeriodPx) {
            val estRadius = (size.toFloat() / previousPeriodPx).coerceIn(minRadius, maxRadius)
            val localMinR = max(minRadius, estRadius * 0.80f)
            val localMaxR = min(maxRadius, estRadius * 1.20f)
            val localAngles = FloatArray(15) { i -> previousRotationDeg - 14f + i * 2f }
            val (locR, locDeg) = searchGrid(
                magR, magG, magB, size, half,
                ringBaselineR, ringBaselineG, ringBaselineB,
                floorR, floorG, floorB,
                localMinR, localMaxR, 0.5f,
                localAngles
            )
            val locPeak = refineChannelPeak(magR, size, half, locR, CarrierConfig.ANGLE_REF_Y_DEG + locDeg)
            val locIdx = locR.roundToInt().coerceIn(1, half - 1)
            val locSnrR = sampleShiftedSpectrum(magR, size, half, locPeak.radius, locPeak.angleDeg) / max(ringBaselineR[locIdx], 1e-6f)
            val locSnrG = sampleShiftedSpectrum(magG, size, half, locPeak.radius, locPeak.angleDeg) / max(ringBaselineG[locIdx], 1e-6f)
            val locConf = (((ln(1f + locSnrR) + ln(1f + locSnrG)) / 2f - 1.0f) / 3.0f).coerceIn(0f, 1f)
            if (locConf >= 0.35f) {
                bestRadius = locR
                bestRotDeg = locDeg
                usedLocalLock = true
            }
        }

        if (!usedLocalLock) {
            val (globR, globDeg) = searchCoarseGlobal(
                magR, magG, magB, size, half,
                ringBaselineR, ringBaselineG, ringBaselineB,
                floorR, floorG, floorB,
                minRadius, maxRadius
            )
            bestRadius = globR
            bestRotDeg = globDeg
        }

        // Fine search around (bestRadius, bestRotDeg)
        val fineMinR = max(minRadius, bestRadius - 1.5f)
        val fineMaxR = min(maxRadius, bestRadius + 1.5f)
        val fineAngles = FloatArray(13) { i -> (bestRotDeg - 3f) + i * 0.5f }
        val (fineR, fineDeg) = searchGrid(
            magR, magG, magB, size, half,
            ringBaselineR, ringBaselineG, ringBaselineB,
            1e-6f, 1e-6f, 1e-6f,
            fineMinR, fineMaxR, 0.25f,
            fineAngles
        )
        bestRadius = fineR
        bestRotDeg = fineDeg

        // Refine shared Ref/Y peak on unmodulated Red spectrum (sharpest carrier spike)
        val peakRefY = refineChannelPeak(magR, size, half, bestRadius, CarrierConfig.ANGLE_REF_Y_DEG + bestRotDeg)
        val bestChromaRadius = bestRadius / CarrierConfig.CHROMA_PERIOD_SCALE
        val peakCb = refineChannelPeak(magB, size, half, bestChromaRadius, CarrierConfig.ANGLE_CB_DEG + bestRotDeg)
        val peakCr = refineChannelPeak(magB, size, half, bestChromaRadius, CarrierConfig.ANGLE_CR_DEG + bestRotDeg)

        val rIdxY = bestRadius.roundToInt().coerceIn(1, half - 1)
        val snrR = sampleShiftedSpectrum(magR, size, half, peakRefY.radius, peakRefY.angleDeg) / max(ringBaselineR[rIdxY], 1e-6f)
        val snrG = sampleShiftedSpectrum(magG, size, half, peakRefY.radius, peakRefY.angleDeg) / max(ringBaselineG[rIdxY], 1e-6f)

        val avgLogSnr = (ln(1f + snrR) + ln(1f + snrG)) / 2f
        val confidence = ((avgLogSnr - 1.0f) / 3.0f).coerceIn(0f, 1f)
        val isLocked = confidence >= 0.35f

        var vecRefY = CarrierVector(peakRefY.binX / size.toFloat(), peakRefY.binY / size.toFloat())
        var vecCb = CarrierVector(peakCb.binX / size.toFloat(), peakCb.binY / size.toFloat())
        var vecCr = CarrierVector(peakCr.binX / size.toFloat(), peakCr.binY / size.toFloat())

        // 2D power spectrum is 180-deg symmetric; unwrap against previousRotationDeg to keep Y phase polarity continuous across +/-90 deg.
        var finalRotDeg = normalizeAngle180(bestRotDeg)
        if (previousRotationDeg != null && abs(shortestAngleDiffDeg(finalRotDeg, previousRotationDeg)) > 90f) {
            finalRotDeg = normalizeAngle180(finalRotDeg + 180f)
            vecRefY = CarrierVector(-vecRefY.uCyclesPerPx, -vecRefY.vCyclesPerPx)
            vecCb = CarrierVector(-vecCb.uCyclesPerPx, -vecCb.vCyclesPerPx)
            vecCr = CarrierVector(-vecCr.uCyclesPerPx, -vecCr.vCyclesPerPx)
        }

        val detectedPeriod = size.toFloat() / max(1f, peakRefY.radius)
        val tracked = TrackedCarriers(
            refY = vecRefY,
            cb = vecCb,
            cr = vecCr,
            confidence = confidence,
            detectedPeriodPx = detectedPeriod,
            detectedRotationDeg = finalRotDeg,
            isLocked = isLocked
        )

        val spectrumArgb = if (generateSpectrumArgb) {
            renderSpectrumHud(magR, magG, magB, size, half, peakRefY, peakCb, peakCr, isLocked)
        } else {
            null
        }

        return TrackingResult(tracked, spectrumArgb)
    }

    private data class PeakCoords(
        val binX: Float,
        val binY: Float,
        val radius: Float,
        val angleDeg: Double
    )

    private fun refineChannelPeak(
        shiftedMag: FloatArray,
        size: Int,
        half: Int,
        estRadius: Float,
        estAngleDeg: Double
    ): PeakCoords {
        val rad = estAngleDeg * PI / 180.0
        val nominalU = estRadius * cos(rad).toFloat()
        val nominalV = estRadius * sin(rad).toFloat()
        val cx = half + nominalU.roundToInt()
        val cy = half + nominalV.roundToInt()

        var maxX = cx.coerceIn(1, size - 2)
        var maxY = cy.coerceIn(1, size - 2)
        var maxVal = -1f

        for (dy in -2..2) {
            val y = (cy + dy).coerceIn(1, size - 2)
            for (dx in -2..2) {
                val x = (cx + dx).coerceIn(1, size - 2)
                val v = shiftedMag[y * size + x]
                if (v > maxVal) {
                    maxVal = v
                    maxX = x
                    maxY = y
                }
            }
        }

        val lC = ln(max(shiftedMag[maxY * size + maxX], 1e-6f))
        val lL = ln(max(shiftedMag[maxY * size + (maxX - 1)], 1e-6f))
        val lR = ln(max(shiftedMag[maxY * size + (maxX + 1)], 1e-6f))
        val lU = ln(max(shiftedMag[(maxY - 1) * size + maxX], 1e-6f))
        val lD = ln(max(shiftedMag[(maxY + 1) * size + maxX], 1e-6f))

        val denomX = (lL - 2f * lC + lR)
        val denomY = (lU - 2f * lC + lD)
        val offsetX = if (abs(denomX) > 1e-5f) (0.5f * (lL - lR) / denomX).coerceIn(-0.5f, 0.5f) else 0f
        val offsetY = if (abs(denomY) > 1e-5f) (0.5f * (lU - lD) / denomY).coerceIn(-0.5f, 0.5f) else 0f

        val binX = (maxX - half) + offsetX
        val binY = (maxY - half) + offsetY
        val radius = sqrt(binX * binX + binY * binY)
        val angleDeg = atan2(binY.toDouble(), binX.toDouble()) * 180.0 / PI
        return PeakCoords(binX, binY, radius, angleDeg)
    }

    private fun normalizeAngle180(deg: Float): Float {
        var d = ((deg % 360f) + 360f) % 360f
        if (d > 180f) d -= 360f
        return d
    }

    private fun shortestAngleDiffDeg(a: Float, b: Float): Float = normalizeAngle180(a - b)

    private fun searchCoarseGlobal(
        magR: FloatArray,
        magG: FloatArray,
        magB: FloatArray,
        size: Int,
        half: Int,
        ringBaselineR: FloatArray,
        ringBaselineG: FloatArray,
        ringBaselineB: FloatArray,
        floorR: Float,
        floorG: Float,
        floorB: Float,
        minRadius: Float,
        maxRadius: Float
    ): Pair<Float, Float> {
        var bestScore = Float.NEGATIVE_INFINITY
        var bestRadius = (minRadius + maxRadius) * 0.5f
        var bestRotDeg = 0f

        var r = minRadius
        while (r <= maxRadius) {
            val rChroma = r / CarrierConfig.CHROMA_PERIOD_SCALE
            val rIdxY = r.roundToInt().coerceIn(1, half - 1)
            val rIdxC = rChroma.roundToInt().coerceIn(1, half - 1)
            val invBaseR = 1f / max(ringBaselineR[rIdxY], floorR)
            val invBaseG = 1f / max(ringBaselineG[rIdxY], floorG)
            val invBaseB = 1f / max(ringBaselineB[rIdxC], floorB)

            for (ri in 0 until COARSE_ROT_COUNT) {
                val cRY = coarseCosRefY[ri]
                val sRY = coarseSinRefY[ri]
                val pR = sampleShiftedSpectrumCosSin(magR, size, half, r, cRY, sRY) * invBaseR
                val pG = sampleShiftedSpectrumCosSin(magG, size, half, r, cRY, sRY) * invBaseG
                val pCb = sampleShiftedSpectrumCosSin(magB, size, half, rChroma, coarseCosCb[ri], coarseSinCb[ri]) * invBaseB
                val pCr = sampleShiftedSpectrumCosSin(magB, size, half, rChroma, coarseCosCr[ri], coarseSinCr[ri]) * invBaseB

                val score = 1.5f * ln(1f + pR) + 1.5f * ln(1f + pG) + 0.75f * ln(1f + pCb) + 0.75f * ln(1f + pCr)
                if (score > bestScore) {
                    bestScore = score
                    bestRadius = r
                    bestRotDeg = coarseRotDeg[ri]
                }
            }
            r += 0.5f
        }
        return bestRadius to bestRotDeg
    }

    private fun searchGrid(
        magR: FloatArray,
        magG: FloatArray,
        magB: FloatArray,
        size: Int,
        half: Int,
        ringBaselineR: FloatArray,
        ringBaselineG: FloatArray,
        ringBaselineB: FloatArray,
        floorR: Float,
        floorG: Float,
        floorB: Float,
        minRadius: Float,
        maxRadius: Float,
        radiusStep: Float,
        angles: FloatArray
    ): Pair<Float, Float> {
        val count = angles.size
        val cosRY = FloatArray(count) { i -> cos((CarrierConfig.ANGLE_REF_Y_DEG + angles[i]) * PI / 180.0).toFloat() }
        val sinRY = FloatArray(count) { i -> sin((CarrierConfig.ANGLE_REF_Y_DEG + angles[i]) * PI / 180.0).toFloat() }
        val cosCb = FloatArray(count) { i -> cos((CarrierConfig.ANGLE_CB_DEG + angles[i]) * PI / 180.0).toFloat() }
        val sinCb = FloatArray(count) { i -> sin((CarrierConfig.ANGLE_CB_DEG + angles[i]) * PI / 180.0).toFloat() }
        val cosCr = FloatArray(count) { i -> cos((CarrierConfig.ANGLE_CR_DEG + angles[i]) * PI / 180.0).toFloat() }
        val sinCr = FloatArray(count) { i -> sin((CarrierConfig.ANGLE_CR_DEG + angles[i]) * PI / 180.0).toFloat() }

        var bestScore = Float.NEGATIVE_INFINITY
        var bestRadius = (minRadius + maxRadius) * 0.5f
        var bestRotDeg = angles[0]

        var r = minRadius
        while (r <= maxRadius) {
            val rChroma = r / CarrierConfig.CHROMA_PERIOD_SCALE
            val rIdxY = r.roundToInt().coerceIn(1, half - 1)
            val rIdxC = rChroma.roundToInt().coerceIn(1, half - 1)
            val invBaseR = 1f / max(ringBaselineR[rIdxY], floorR)
            val invBaseG = 1f / max(ringBaselineG[rIdxY], floorG)
            val invBaseB = 1f / max(ringBaselineB[rIdxC], floorB)

            for (i in 0 until count) {
                val cRY = cosRY[i]
                val sRY = sinRY[i]
                val pR = sampleShiftedSpectrumCosSin(magR, size, half, r, cRY, sRY) * invBaseR
                val pG = sampleShiftedSpectrumCosSin(magG, size, half, r, cRY, sRY) * invBaseG
                val pCb = sampleShiftedSpectrumCosSin(magB, size, half, rChroma, cosCb[i], sinCb[i]) * invBaseB
                val pCr = sampleShiftedSpectrumCosSin(magB, size, half, rChroma, cosCr[i], sinCr[i]) * invBaseB

                val score = 1.5f * ln(1f + pR) + 1.5f * ln(1f + pG) + 0.75f * ln(1f + pCb) + 0.75f * ln(1f + pCr)
                if (score > bestScore) {
                    bestScore = score
                    bestRadius = r
                    bestRotDeg = angles[i]
                }
            }
            r += radiusStep
        }
        return bestRadius to bestRotDeg
    }

    private fun unpackShiftedPowerSpectrumRG(
        reRG: FloatArray,
        imRG: FloatArray,
        magR: FloatArray,
        magG: FloatArray,
        size: Int
    ) {
        val half = size / 2
        val mask = size - 1
        for (ky in 0 until size) {
            val sy = (ky + half) and mask
            val row = ky * size
            val conjRow = ((size - ky) and mask) * size
            val dstRow = sy * size
            for (kx in 0 until size) {
                val sx = (kx + half) and mask
                val idx = row + kx
                val conjIdx = conjRow + ((size - kx) and mask)
                val a = reRG[idx]
                val b = imRG[idx]
                val c = reRG[conjIdx]
                val d = imRG[conjIdx]
                val rRe = a + c
                val rIm = b - d
                val gRe = b + d
                val gIm = c - a
                magR[dstRow + sx] = 0.25f * (rRe * rRe + rIm * rIm)
                magG[dstRow + sx] = 0.25f * (gRe * gRe + gIm * gIm)
            }
        }
    }

    private fun shiftedPowerSpectrum(re: FloatArray, im: FloatArray, out: FloatArray, size: Int) {
        val half = size / 2
        val mask = size - 1
        for (y in 0 until size) {
            val sy = (y + half) and mask
            val srcRow = y * size
            val dstRow = sy * size
            for (x in 0 until size) {
                val sx = (x + half) and mask
                val r = re[srcRow + x]
                val i = im[srcRow + x]
                out[dstRow + sx] = r * r + i * i
            }
        }
    }

    private fun computeRingBaseline(
        shiftedMag: FloatArray,
        ringLut: IntArray,
        size: Int,
        half: Int,
        sums: FloatArray,
        counts: IntArray
    ): FloatArray {
        sums.fill(0f)
        counts.fill(0)
        val n = size * size
        for (i in 0 until n) {
            val r = ringLut[i]
            if (r > 0) {
                sums[r] += shiftedMag[i]
                counts[r]++
            }
        }
        val means = FloatArray(half) { 1e-6f }
        for (r in 1 until half) {
            if (counts[r] > 0) {
                means[r] = sums[r] / counts[r]
            }
        }
        return means
    }

    private fun sampleShiftedSpectrum(
        shiftedMag: FloatArray,
        size: Int,
        half: Int,
        radius: Float,
        angleDeg: Double
    ): Float {
        val rad = angleDeg * PI / 180.0
        return sampleShiftedSpectrumCosSin(shiftedMag, size, half, radius, cos(rad).toFloat(), sin(rad).toFloat())
    }

    private fun sampleShiftedSpectrumCosSin(
        shiftedMag: FloatArray,
        size: Int,
        half: Int,
        radius: Float,
        cosA: Float,
        sinA: Float
    ): Float {
        val fx = half + radius * cosA
        val fy = half + radius * sinA
        val x0 = fx.toInt().coerceIn(0, size - 2)
        val y0 = fy.toInt().coerceIn(0, size - 2)
        val tx = (fx - x0).coerceIn(0f, 1f)
        val ty = (fy - y0).coerceIn(0f, 1f)

        val v00 = shiftedMag[y0 * size + x0]
        val v10 = shiftedMag[y0 * size + x0 + 1]
        val v01 = shiftedMag[(y0 + 1) * size + x0]
        val v11 = shiftedMag[(y0 + 1) * size + x0 + 1]
        val top = v00 + (v10 - v00) * tx
        val bot = v01 + (v11 - v01) * tx
        return top + (bot - top) * ty
    }

    private fun renderSpectrumHud(
        magR: FloatArray,
        magG: FloatArray,
        magB: FloatArray,
        size: Int,
        half: Int,
        peakRefY: PeakCoords,
        peakCb: PeakCoords,
        peakCr: PeakCoords,
        isLocked: Boolean
    ): IntArray {
        val out = IntArray(size * size)
        var maxLog = 1f
        for (i in 0 until size * size) {
            val lr = ln(1f + magR[i])
            val lg = ln(1f + magG[i])
            val lb = ln(1f + magB[i])
            val m = max(lr, max(lg, lb))
            if (m > maxLog) maxLog = m
        }
        val invMax = 1f / max(maxLog * 0.85f, 1e-4f)
        for (i in 0 until size * size) {
            val r = (ln(1f + magR[i]) * invMax).coerceIn(0f, 1f)
            val g = (ln(1f + magG[i]) * invMax).coerceIn(0f, 1f)
            val b = (ln(1f + magB[i]) * invMax).coerceIn(0f, 1f)
            out[i] = (0xFF shl 24) or
                ((r * 255f).roundToInt() shl 16) or
                ((g * 255f).roundToInt() shl 8) or
                (b * 255f).roundToInt()
        }

        val colorRefY = if (isLocked) 0xFFFFEE55.toInt() else 0xFFFFAA44.toInt()
        val colorCb = if (isLocked) 0xFF55BBFF.toInt() else 0xFFFFAA44.toInt()
        val colorCr = if (isLocked) 0xFFFF66FF.toInt() else 0xFFFFAA44.toInt()
        drawCrosshair(out, size, half + peakRefY.binX.roundToInt(), half + peakRefY.binY.roundToInt(), colorRefY)
        drawCrosshair(out, size, half - peakRefY.binX.roundToInt(), half - peakRefY.binY.roundToInt(), colorRefY)
        drawCrosshair(out, size, half + peakCb.binX.roundToInt(), half + peakCb.binY.roundToInt(), colorCb)
        drawCrosshair(out, size, half - peakCb.binX.roundToInt(), half - peakCb.binY.roundToInt(), colorCb)
        drawCrosshair(out, size, half + peakCr.binX.roundToInt(), half + peakCr.binY.roundToInt(), colorCr)
        drawCrosshair(out, size, half - peakCr.binX.roundToInt(), half - peakCr.binY.roundToInt(), colorCr)
        return out
    }

    private fun drawCrosshair(buf: IntArray, size: Int, cx: Int, cy: Int, argb: Int) {
        for (d in -3..3) {
            if (d == 0) continue
            val x = cx + d
            if (x in 0 until size && cy in 0 until size) {
                buf[cy * size + x] = argb
            }
            val y = cy + d
            if (cx in 0 until size && y in 0 until size) {
                buf[y * size + cx] = argb
            }
        }
    }
}
