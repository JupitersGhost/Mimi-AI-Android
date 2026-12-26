package com.chirasu.mimiai.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import com.chirasu.mimiai.data.CharacterEntity
import com.chirasu.mimiai.data.CharacterModeEntity

fun hexColor(hex: String?, fallback: Color): Color {
    if (hex.isNullOrBlank()) return fallback
    return runCatching {
        val clean = hex.removePrefix("#").trim()
        val value = clean.toLong(16)
        // Color(Int) interprets the value as packed ARGB. Color(ULong) expects Compose's
        // internal half-float + color-space encoding, which is NOT the same thing.
        when (clean.length) {
            6 -> Color((0xFF000000L or value).toInt())
            8 -> Color(value.toInt())
            else -> fallback
        }
    }.getOrDefault(fallback)
}

data class CharacterPalette(
    val primary: Color,
    val secondary: Color,
    val accent: Color,
    val background: Color,
    val surface: Color,
)

fun palette(character: CharacterEntity, mode: CharacterModeEntity?): CharacterPalette = CharacterPalette(
    primary = hexColor(mode?.primaryHex ?: character.primaryHex, Color(0xFFA87CFF)),
    secondary = hexColor(mode?.secondaryHex ?: character.secondaryHex, Color(0xFFD7C4FF)),
    accent = hexColor(mode?.accentHex ?: character.accentHex, Color(0xFF7BE7FF)),
    background = hexColor(mode?.backgroundHex ?: character.backgroundHex, Color(0xFF100B1D)),
    surface = hexColor(mode?.surfaceHex ?: character.surfaceHex, Color(0xFF211733)),
)

@Composable
fun CharacterTheme(character: CharacterEntity, mode: CharacterModeEntity?, content: @Composable () -> Unit) {
    val p = palette(character, mode)
    val primary by animateColorAsState(p.primary, tween(320), label = "themePrimary")
    val secondary by animateColorAsState(p.secondary, tween(320), label = "themeSecondary")
    val accent by animateColorAsState(p.accent, tween(320), label = "themeAccent")
    val background by animateColorAsState(p.background, tween(320), label = "themeBackground")
    val surface by animateColorAsState(p.surface, tween(320), label = "themeSurface")
    val scheme = darkColorScheme(
        primary = primary,
        secondary = secondary,
        tertiary = accent,
        background = background,
        surface = surface,
        surfaceVariant = surface.copy(alpha = 0.82f),
        onPrimary = Color.Black,
        onSecondary = Color.Black,
        onTertiary = Color.Black,
        onBackground = Color(0xFFF7F2FC),
        onSurface = Color(0xFFF7F2FC),
        onSurfaceVariant = Color(0xFFD9D0E2),
    )
    MaterialTheme(colorScheme = scheme, typography = MaterialTheme.typography, content = content)
}

@Composable
fun CyberTheme(content: @Composable () -> Unit) {
    val scheme: ColorScheme = darkColorScheme(
        primary = Color(0xFF62D8FF),
        secondary = Color(0xFF7A8CFF),
        tertiary = Color(0xFF37FFC8),
        background = Color(0xFF060A11),
        surface = Color(0xFF0D1521),
        surfaceVariant = Color(0xFF132234),
        onPrimary = Color(0xFF001019),
        onSecondary = Color.White,
        onTertiary = Color.Black,
        onBackground = Color(0xFFE8F6FF),
        onSurface = Color(0xFFE8F6FF),
        onSurfaceVariant = Color(0xFFB7D5E8),
    )
    MaterialTheme(colorScheme = scheme, typography = MaterialTheme.typography, content = content)
}
