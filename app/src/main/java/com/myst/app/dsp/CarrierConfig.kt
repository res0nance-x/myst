package com.myst.app.dsp

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Spatial-carrier configuration and data types for Relative Color Phase Myst encoding.
 * - Red (45 deg): constant-amplitude reference wave
 * - Green (45 deg): constant-amplitude luminance (Y) phase modulation (+/- 60 deg)
 * - Blue (105 deg, 165 deg): Cb and Cr at 1.4x period
 */
object CarrierConfig {
    const val ANGLE_REF_Y_DEG = 45.0
    const val ANGLE_CB_DEG = 105.0
    const val ANGLE_CR_DEG = 165.0
    const val CHROMA_PERIOD_SCALE = 1.4f
    const val PHASE_SWING_RAD = (PI / 3.0).toFloat()
    const val PHASE_SWING_TURNS = 1.0 / 6.0

    fun carrierVectorForAngle(periodPx: Float, angleDeg: Double): CarrierVector {
        val rad = angleDeg * PI / 180.0
        val invPeriod = 1.0 / periodPx.toDouble()
        return CarrierVector(
            uCyclesPerPx = (cos(rad) * invPeriod).toFloat(),
            vCyclesPerPx = (sin(rad) * invPeriod).toFloat()
        )
    }

    fun defaultCarriersFor(
        periodPx: Float,
        rotationDeg: Float = 0f,
        confidence: Float = 0f,
        isLocked: Boolean = false
    ): TrackedCarriers {
        val chromaPeriod = periodPx * CHROMA_PERIOD_SCALE
        return TrackedCarriers(
            refY = carrierVectorForAngle(periodPx, ANGLE_REF_Y_DEG + rotationDeg),
            cb = carrierVectorForAngle(chromaPeriod, ANGLE_CB_DEG + rotationDeg),
            cr = carrierVectorForAngle(chromaPeriod, ANGLE_CR_DEG + rotationDeg),
            confidence = confidence,
            detectedPeriodPx = periodPx,
            detectedRotationDeg = rotationDeg,
            isLocked = isLocked
        )
    }
}

data class EncodeParams(
    val carrierPeriodPx: Float = 12f,
    val carrierStrength: Float = 0.45f,
    val hiddenBlurSigma: Float = 1.4f
)

data class CarrierVector(
    val uCyclesPerPx: Float,
    val vCyclesPerPx: Float
) {
    val frequency: Float
        get() = hypot(uCyclesPerPx, vCyclesPerPx)

    val periodPx: Float
        get() {
            val f = frequency
            return if (f > 1e-6f) 1f / f else Float.POSITIVE_INFINITY
        }

    val angleDeg: Float
        get() = (atan2(vCyclesPerPx.toDouble(), uCyclesPerPx.toDouble()) * 180.0 / PI).toFloat()
}

data class TrackedCarriers(
    val refY: CarrierVector,
    val cb: CarrierVector,
    val cr: CarrierVector,
    val confidence: Float,
    val detectedPeriodPx: Float,
    val detectedRotationDeg: Float,
    val isLocked: Boolean
)
