package com.myst.app.dsp

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Pure-Kotlin procedural presets for hidden RGB layers and visible cover artwork.
 */
object SamplePatterns {

    enum class HiddenPreset(val label: String) {
        NEON_SHAPES("Neon Shapes"),
        SPECTRAL_RINGS("Spectral Rings"),
        COLOR_CHECKER("Color Grid")
    }

    enum class CoverPreset(val label: String) {
        NONE("Neutral Weave"),
        SOFT_GRADIENT("Soft Gradient"),
        BOLD_POSTER("Bold Geometric")
    }

    fun generateHidden(preset: HiddenPreset, width: Int, height: Int): IntArray {
        return when (preset) {
            HiddenPreset.NEON_SHAPES -> generateNeonShapes(width, height)
            HiddenPreset.SPECTRAL_RINGS -> generateSpectralRings(width, height)
            HiddenPreset.COLOR_CHECKER -> generateColorChecker(width, height)
        }
    }

    fun generateCover(preset: CoverPreset, width: Int, height: Int): IntArray? {
        return when (preset) {
            CoverPreset.NONE -> null
            CoverPreset.SOFT_GRADIENT -> generateSoftGradient(width, height)
            CoverPreset.BOLD_POSTER -> generateBoldPoster(width, height)
        }
    }

    private fun generateNeonShapes(width: Int, height: Int): IntArray {
        val out = IntArray(width * height)
        val invW = 1f / width.coerceAtLeast(1)
        val invH = 1f / height.coerceAtLeast(1)

        for (y in 0 until height) {
            val ny = y * invH
            val row = y * width
            for (x in 0 until width) {
                val nx = x * invW

                var r = 0.04f
                var g = 0.05f
                var b = 0.08f

                // Cyan ring top-left
                val d1 = hypot(nx - 0.30f, ny - 0.34f)
                if (d1 in 0.11f..0.21f) {
                    g = 0.92f
                    b = 1.0f
                    r = 0.10f
                }

                // Coral/Red disc top-right
                val d2 = hypot(nx - 0.70f, ny - 0.34f)
                if (d2 < 0.17f) {
                    r = 1.0f
                    g = 0.25f
                    b = 0.22f
                }

                // Bright lime diamond bottom-left
                val dx3 = kotlin.math.abs(nx - 0.32f)
                val dy3 = kotlin.math.abs(ny - 0.70f)
                if (dx3 + dy3 < 0.19f) {
                    r = 0.25f
                    g = 1.0f
                    b = 0.30f
                }

                // Gold/Magenta star-ish bar bottom-right
                if (nx in 0.54f..0.86f && ny in 0.56f..0.82f) {
                    val checker = (((nx * 12f).toInt() + (ny * 12f).toInt()) and 1) == 0
                    if (checker) {
                        r = 1.0f
                        g = 0.85f
                        b = 0.12f
                    } else {
                        r = 0.85f
                        g = 0.15f
                        b = 0.95f
                    }
                }

                // White crosshair at center
                if ((kotlin.math.abs(nx - 0.5f) < 0.015f && kotlin.math.abs(ny - 0.5f) < 0.12f) ||
                    (kotlin.math.abs(ny - 0.5f) < 0.015f && kotlin.math.abs(nx - 0.5f) < 0.12f)
                ) {
                    r = 1f
                    g = 1f
                    b = 1f
                }

                out[row + x] = packRgb(r, g, b)
            }
        }
        return out
    }

    private fun generateSpectralRings(width: Int, height: Int): IntArray {
        val out = IntArray(width * height)
        val invMin = 1f / minOf(width, height).coerceAtLeast(1)
        val cx = width * 0.5f
        val cy = height * 0.5f

        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                val dx = (x - cx) * invMin
                val dy = (y - cy) * invMin
                val dist = hypot(dx, dy)
                val angle = atan2(dy.toDouble(), dx.toDouble())
                val ring = 0.5f + 0.5f * cos(dist * 34.0).toFloat()
                val petal = 0.5f + 0.5f * sin(angle * 6.0).toFloat()

                val mask = if (dist < 0.44f) 1f else 0.15f
                val r = mask * (0.5f + 0.5f * cos(angle).toFloat()) * ring
                val g = mask * (0.5f + 0.5f * cos(angle + 2.094).toFloat()) * max(ring, petal * 0.8f)
                val b = mask * (0.5f + 0.5f * cos(angle + 4.188).toFloat()) * petal

                out[row + x] = packRgb(r, g, b)
            }
        }
        return out
    }

    private fun generateColorChecker(width: Int, height: Int): IntArray {
        val palette = arrayOf(
            floatArrayOf(1.0f, 0.18f, 0.18f),
            floatArrayOf(0.18f, 0.95f, 0.28f),
            floatArrayOf(0.18f, 0.45f, 1.0f),
            floatArrayOf(1.0f, 0.88f, 0.12f),
            floatArrayOf(0.12f, 0.92f, 0.95f),
            floatArrayOf(0.95f, 0.20f, 0.90f),
            floatArrayOf(0.96f, 0.96f, 0.96f),
            floatArrayOf(0.12f, 0.12f, 0.16f)
        )
        val out = IntArray(width * height)
        for (y in 0 until height) {
            val gy = (y * 4) / height.coerceAtLeast(1)
            val row = y * width
            for (x in 0 until width) {
                val gx = (x * 4) / width.coerceAtLeast(1)
                val cell = palette[(gy * 4 + gx) % palette.size]
                val border = (x % (width / 4).coerceAtLeast(1) < 6) || (y % (height / 4).coerceAtLeast(1) < 6)
                if (border) {
                    out[row + x] = packRgb(0.05f, 0.05f, 0.07f)
                } else {
                    out[row + x] = packRgb(cell[0], cell[1], cell[2])
                }
            }
        }
        return out
    }

    private fun generateSoftGradient(width: Int, height: Int): IntArray {
        val out = IntArray(width * height)
        val invW = 1f / width.coerceAtLeast(1)
        val invH = 1f / height.coerceAtLeast(1)
        for (y in 0 until height) {
            val ny = y * invH
            val row = y * width
            for (x in 0 until width) {
                val nx = x * invW
                val wave = 0.5f + 0.5f * sin((nx * 2.5 + ny * 1.5) * PI).toFloat()
                val r = 0.25f + 0.55f * nx
                val g = 0.30f + 0.45f * wave
                val b = 0.35f + 0.50f * (1f - ny)
                out[row + x] = packRgb(r, g, b)
            }
        }
        return out
    }

    private fun generateBoldPoster(width: Int, height: Int): IntArray {
        val out = IntArray(width * height)
        val invW = 1f / width.coerceAtLeast(1)
        val invH = 1f / height.coerceAtLeast(1)
        for (y in 0 until height) {
            val ny = y * invH
            val row = y * width
            for (x in 0 until width) {
                val nx = x * invW
                val d = hypot(nx - 0.5f, ny - 0.45f)
                val band = sin((nx * 4.0 - ny * 2.5) * PI).toFloat() > 0f
                val r: Float
                val g: Float
                val b: Float
                if (d < 0.28f) {
                    r = 0.90f; g = 0.62f; b = 0.28f
                } else if (band) {
                    r = 0.18f; g = 0.36f; b = 0.58f
                } else {
                    r = 0.84f; g = 0.80f; b = 0.72f
                }
                out[row + x] = packRgb(r, g, b)
            }
        }
        return out
    }

    private fun packRgb(r: Float, g: Float, b: Float): Int {
        val ri = (r.coerceIn(0f, 1f) * 255f).roundToInt()
        val gi = (g.coerceIn(0f, 1f) * 255f).roundToInt()
        val bi = (b.coerceIn(0f, 1f) * 255f).roundToInt()
        return (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
    }
}
