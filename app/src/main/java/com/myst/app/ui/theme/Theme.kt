package com.myst.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val MystObsidian = Color(0xFF090C12)
val MystSurface = Color(0xFF121822)
val MystSurfaceVariant = Color(0xFF1B2433)
val MystCyan = Color(0xFF38E8FF)
val MystMagenta = Color(0xFFE056FD)
val MystEmerald = Color(0xFF34D399)
val MystAmber = Color(0xFFFBBF24)

private val DarkColors = darkColorScheme(
    primary = MystCyan,
    onPrimary = Color(0xFF00242A),
    secondary = MystMagenta,
    onSecondary = Color(0xFF2B0036),
    tertiary = MystEmerald,
    background = MystObsidian,
    onBackground = Color(0xFFEAF0F7),
    surface = MystSurface,
    onSurface = Color(0xFFEAF0F7),
    surfaceVariant = MystSurfaceVariant,
    onSurfaceVariant = Color(0xFF9FB0C7),
    outline = Color(0xFF2E3B4E)
)

@Composable
fun MystTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkColors,
        content = content
    )
}
