package com.myst.app.encoding

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ExportPresetTest {

    @Test
    fun `resolveFor preserves source aspect ratio when scaling down and up`() {
        // 12 MP 4:3 photo -> 1080p downscale & Poster upscale
        val d1080 = ExportPreset.HD_1920.resolveFor(4032, 3024)
        assertEquals(1920, d1080.width)
        assertEquals(1440, d1080.height)
        assertFalse(d1080.wasCapped)

        // Small 4:3 web image -> upscaled to Poster
        val dPoster = ExportPreset.POSTER_5400.resolveFor(1000, 750)
        assertEquals(5400, dPoster.width)
        assertEquals(4050, dPoster.height)
        assertEquals(5.4f, dPoster.scaleFactor, 0.01f)
        assertFalse(dPoster.wasCapped)

        // Portrait 3:4 photo keeps portrait orientation
        val dPortrait = ExportPreset.QHD_2560.resolveFor(3024, 4032)
        assertEquals(1920, dPortrait.width)
        assertEquals(2560, dPortrait.height)
        assertFalse(dPortrait.wasCapped)

        // 16:9 HD keeps 16:9 across presets
        val dScreen = ExportPreset.SCREEN_1440.resolveFor(1920, 1080)
        assertEquals(1440, dScreen.width)
        assertEquals(810, dScreen.height)
    }

    @Test
    fun `original caps oversized 50 MP photo safely while keeping 12 MP uncapped`() {
        val d12mp = ExportPreset.ORIGINAL.resolveFor(4032, 3024)
        assertEquals(4032, d12mp.width)
        assertEquals(3024, d12mp.height)
        assertFalse(d12mp.wasCapped)

        val d50mp = ExportPreset.ORIGINAL.resolveFor(8160, 6120)
        assertTrue(d50mp.wasCapped)
        assertTrue(d50mp.width <= ExportPreset.MAX_EXPORT_LONG_EDGE)
        assertTrue(d50mp.height <= ExportPreset.MAX_EXPORT_LONG_EDGE)
        assertTrue(d50mp.width.toLong() * d50mp.height.toLong() <= ExportPreset.MAX_EXPORT_PIXELS)
        val srcRatio = 8160.0 / 6120.0
        val outRatio = d50mp.width.toDouble() / d50mp.height.toDouble()
        assertTrue("Aspect ratio drifted: $outRatio vs $srcRatio", abs(outRatio - srcRatio) < 0.01)
    }

    @Test
    fun `previewDimensionsFor preserves aspect ratio across square, landscape, portrait, and extreme panorama`() {
        assertEquals(512 to 512, ExportPreset.previewDimensionsFor(1024, 1024))
        assertEquals(640 to 480, ExportPreset.previewDimensionsFor(4032, 3024))
        assertEquals(480 to 640, ExportPreset.previewDimensionsFor(3024, 4032))

        val (panoW, panoH) = ExportPreset.previewDimensionsFor(6000, 1000)
        assertEquals(640, panoW)
        assertTrue("Panorama preview height too small: $panoH", panoH in 105..109)
    }
}
