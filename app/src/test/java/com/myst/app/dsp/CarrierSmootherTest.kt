package com.myst.app.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarrierSmootherTest {

    @Test
    fun `initial lock snaps immediately and subsequent updates smooth jitter`() {
        val smoother = CarrierSmoother()
        val first = CarrierConfig.defaultCarriersFor(periodPx = 12f, rotationDeg = 5f, confidence = 0.8f, isLocked = true)
        val out1 = smoother.update(first)
        assertTrue(out1.isLocked)
        assertEquals(12f, out1.detectedPeriodPx, 1e-4f)
        assertEquals(5f, out1.detectedRotationDeg, 1e-4f)

        // Small jitter (+1.0 px, +2.0 deg) should be damped, not snapped
        val jittered = CarrierConfig.defaultCarriersFor(periodPx = 13f, rotationDeg = 7f, confidence = 0.8f, isLocked = true)
        val out2 = smoother.update(jittered)
        assertTrue(out2.detectedPeriodPx in 12.1f..12.5f)
        assertTrue(out2.detectedRotationDeg in 5.2f..6.0f)
    }

    @Test
    fun `single outlier is rejected while sustained jump is accepted on second frame`() {
        val smoother = CarrierSmoother()
        smoother.update(CarrierConfig.defaultCarriersFor(12f, 0f, 0.85f, isLocked = true))

        // Single wild outlier (+60% period) should be ignored
        val glitch = CarrierConfig.defaultCarriersFor(19f, 35f, 0.7f, isLocked = true)
        val afterGlitch = smoother.update(glitch)
        assertEquals(12f, afterGlitch.detectedPeriodPx, 0.01f)
        assertEquals(0f, afterGlitch.detectedRotationDeg, 0.01f)

        // Second agreeing frame confirms real move
        val confirmed = CarrierConfig.defaultCarriersFor(19.2f, 34f, 0.8f, isLocked = true)
        val afterConfirm = smoother.update(confirmed)
        assertEquals(19.2f, afterConfirm.detectedPeriodPx, 0.01f)
        assertEquals(34f, afterConfirm.detectedRotationDeg, 0.01f)
    }

    @Test
    fun `lock holds across brief misses and unlocks after threshold`() {
        val smoother = CarrierSmoother()
        smoother.update(CarrierConfig.defaultCarriersFor(12f, 10f, 0.8f, isLocked = true))

        val miss = CarrierConfig.defaultCarriersFor(12f, 0f, 0.1f, isLocked = false)
        assertTrue(smoother.update(miss).isLocked)
        assertTrue(smoother.update(miss).isLocked)
        assertTrue(smoother.update(miss).isLocked)
        assertFalse(smoother.update(miss).isLocked)
    }
}
