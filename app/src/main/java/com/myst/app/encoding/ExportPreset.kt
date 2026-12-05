package com.myst.app.encoding

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Aspect-ratio-preserving export sizing tiers and preview sizing helpers.
 * Scales smoothly from source dimensions (up or down) toward a target long-edge size
 * while capping memory within 36 MP / 7200 px.
 */
enum class ExportPreset(
    val label: String,
    val longEdgePx: Int?
) {
    ORIGINAL("Original", null),
    SCREEN_1440("Screen", 1440),
    HD_1920("1080p", 1920),
    QHD_2560("2K / Print S", 2560),
    UHD_3840("4K / Print M", 3840),
    POSTER_5400("Poster", 5400);

    data class ResolvedDimensions(
        val width: Int,
        val height: Int,
        val scaleFactor: Float,
        val wasCapped: Boolean
    )

    fun resolveFor(srcWidth: Int, srcHeight: Int): ResolvedDimensions {
        val safeW = srcWidth.coerceAtLeast(1)
        val safeH = srcHeight.coerceAtLeast(1)
        val srcLong = max(safeW, safeH).toDouble()
        val desiredScale = if (longEdgePx != null) longEdgePx.toDouble() / srcLong else 1.0
        val maxLongScale = MAX_EXPORT_LONG_EDGE.toDouble() / srcLong
        val maxAreaScale = sqrt(MAX_EXPORT_PIXELS.toDouble() / (safeW.toDouble() * safeH.toDouble()))
        val capScale = min(maxLongScale, maxAreaScale)
        val finalScale = min(desiredScale, capScale)
        val wasCapped = desiredScale > capScale + 1e-6
        val outW = (safeW * finalScale).roundToInt().coerceAtLeast(64)
        val outH = (safeH * finalScale).roundToInt().coerceAtLeast(64)
        return ResolvedDimensions(outW, outH, finalScale.toFloat(), wasCapped)
    }

    fun chipLabelFor(srcWidth: Int, srcHeight: Int): String {
        val d = resolveFor(srcWidth, srcHeight)
        val suffix = if (this == ORIGINAL && d.wasCapped) " • max" else ""
        return "${d.width}×${d.height} ($label$suffix)"
    }

    companion object {
        const val DEFAULT_PRESET_SIZE = 1024
        const val MAX_EXPORT_LONG_EDGE = 7200
        const val MAX_EXPORT_PIXELS = 36_000_000L
        const val PREVIEW_MAX_LONG_EDGE = 640
        const val PREVIEW_SQUARE_EDGE = 512

        fun previewDimensionsFor(srcWidth: Int, srcHeight: Int): Pair<Int, Int> {
            val safeW = srcWidth.coerceAtLeast(1)
            val safeH = srcHeight.coerceAtLeast(1)
            val maxDim = max(safeW, safeH).toDouble()
            val minDim = min(safeW, safeH).toDouble()
            val targetLong = if (maxDim / minDim <= 1.05) PREVIEW_SQUARE_EDGE else PREVIEW_MAX_LONG_EDGE
            val scale = targetLong / maxDim
            val w = (safeW * scale).roundToInt().coerceAtLeast(64)
            val h = (safeH * scale).roundToInt().coerceAtLeast(64)
            return w to h
        }
    }
}
