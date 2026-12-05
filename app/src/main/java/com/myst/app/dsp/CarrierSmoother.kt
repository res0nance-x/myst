package com.myst.app.dsp

import kotlin.math.abs

/**
 * Temporal EMA smoother for 2D FFT carrier tracking with single-frame outlier rejection
 * and brief lock-hold hysteresis across momentary blur or low-contrast frames.
 */
class CarrierSmoother {

    private var lockedState: TrackedCarriers? = null
    private var missedCount = 0
    private var pendingOutlier: TrackedCarriers? = null

    fun currentRotationOrNull(): Float? = lockedState?.detectedRotationDeg

    fun currentPeriodOrNull(): Float? = lockedState?.detectedPeriodPx

    fun reset() {
        lockedState = null
        missedCount = 0
        pendingOutlier = null
    }

    fun update(raw: TrackedCarriers): TrackedCarriers {
        val prev = lockedState

        if (!raw.isLocked) {
            pendingOutlier = null
            if (prev == null) {
                return raw
            }
            missedCount++
            return if (missedCount <= LOCK_HOLD_MISSES) {
                val decayedConf = (prev.confidence * 0.85f).coerceAtLeast(0.25f)
                val held = prev.copy(confidence = decayedConf, isLocked = true)
                lockedState = held
                held
            } else {
                lockedState = null
                raw
            }
        }

        missedCount = 0

        // Snap immediately on first lock acquisition
        if (prev == null) {
            pendingOutlier = null
            lockedState = raw
            return raw
        }

        val aligned = alignPolarity(raw, prev.detectedRotationDeg)
        val periodRelDiff = abs(aligned.detectedPeriodPx - prev.detectedPeriodPx) /
            prev.detectedPeriodPx.coerceAtLeast(1f)
        val rotDiff = abs(shortestAngleDiffDeg(aligned.detectedRotationDeg, prev.detectedRotationDeg))

        if (periodRelDiff > OUTLIER_PERIOD_REL || rotDiff > OUTLIER_ROT_DEG) {
            val pending = pendingOutlier
            if (pending != null) {
                val pDiff = abs(aligned.detectedPeriodPx - pending.detectedPeriodPx) /
                    pending.detectedPeriodPx.coerceAtLeast(1f)
                val rDiff = abs(shortestAngleDiffDeg(aligned.detectedRotationDeg, pending.detectedRotationDeg))
                if (pDiff <= 0.12f && rDiff <= 12f) {
                    // Two consecutive updates agree on the new target: accept jump
                    pendingOutlier = null
                    lockedState = aligned
                    return aligned
                }
            }
            pendingOutlier = aligned
            return prev
        }

        pendingOutlier = null
        val alpha = (0.18f + 0.17f * aligned.confidence).coerceIn(0.18f, 0.35f)
        val unwrappedRot = prev.detectedRotationDeg +
            shortestAngleDiffDeg(aligned.detectedRotationDeg, prev.detectedRotationDeg) * alpha

        val smoothed = TrackedCarriers(
            refY = lerpVec(prev.refY, aligned.refY, alpha),
            cb = lerpVec(prev.cb, aligned.cb, alpha),
            cr = lerpVec(prev.cr, aligned.cr, alpha),
            confidence = lerp(prev.confidence, aligned.confidence, alpha),
            detectedPeriodPx = lerp(prev.detectedPeriodPx, aligned.detectedPeriodPx, alpha),
            detectedRotationDeg = normalizeAngle180(unwrappedRot),
            isLocked = true
        )
        lockedState = smoothed
        return smoothed
    }

    private fun alignPolarity(raw: TrackedCarriers, refRotDeg: Float): TrackedCarriers {
        val diff = abs(shortestAngleDiffDeg(raw.detectedRotationDeg, refRotDeg))
        if (diff <= 90f) return raw
        return raw.copy(
            refY = CarrierVector(-raw.refY.uCyclesPerPx, -raw.refY.vCyclesPerPx),
            cb = CarrierVector(-raw.cb.uCyclesPerPx, -raw.cb.vCyclesPerPx),
            cr = CarrierVector(-raw.cr.uCyclesPerPx, -raw.cr.vCyclesPerPx),
            detectedRotationDeg = normalizeAngle180(raw.detectedRotationDeg + 180f)
        )
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    private fun lerpVec(a: CarrierVector, b: CarrierVector, t: Float): CarrierVector {
        return CarrierVector(
            uCyclesPerPx = lerp(a.uCyclesPerPx, b.uCyclesPerPx, t),
            vCyclesPerPx = lerp(a.vCyclesPerPx, b.vCyclesPerPx, t)
        )
    }

    private fun normalizeAngle180(deg: Float): Float {
        var d = ((deg % 360f) + 360f) % 360f
        if (d > 180f) d -= 360f
        return d
    }

    private fun shortestAngleDiffDeg(a: Float, b: Float): Float = normalizeAngle180(a - b)

    companion object {
        private const val LOCK_HOLD_MISSES = 3
        private const val OUTLIER_PERIOD_REL = 0.22f
        private const val OUTLIER_ROT_DEG = 20f
    }
}
