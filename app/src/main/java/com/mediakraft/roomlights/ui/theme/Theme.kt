package com.mediakraft.roomlights.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toArgb

/**
 * The accent the controls take from the light that is on: its hue, lightened to a pastel so
 * dark text on it is always readable. No light (or a nearly dark one) gives [DefaultAccent].
 */
fun accentFor(light: Color?): Color {
    if (light == null) return DefaultAccent
    val hsv = FloatArray(3)
    android.graphics.Color.colorToHSV(light.copy(alpha = 1f).toArgb(), hsv)
    if (hsv[2] < 0.06f) return DefaultAccent
    return Color(android.graphics.Color.HSVToColor(floatArrayOf(hsv[0], (hsv[1] * 0.5f).coerceAtMost(0.38f), 1f)))
}

private val AppShapes = Shapes(
    extraSmall = ChipShape,
    small = ChipShape,
    medium = CardShape,
    large = CardShape,
    extraLarge = SheetShape
)

/** [accent] tints every control; pass the colour of the light that is on (see [accentFor]). */
@Composable
fun RoomLightsTheme(
    accent: Color = DefaultAccent,
    content: @Composable () -> Unit
) {
    val scheme = remember(accent) {
        val tint = accent.copy(alpha = 0.22f).compositeOver(Color(0xFF14161D))
        darkColorScheme(
            primary = accent,
            onPrimary = OnAccent,
            primaryContainer = tint,
            onPrimaryContainer = TextPrimary,
            secondary = accent,
            onSecondary = OnAccent,
            secondaryContainer = tint,
            onSecondaryContainer = TextPrimary,
            tertiary = accent,
            onTertiary = OnAccent,
            background = BgColor,
            onBackground = TextPrimary,
            surface = SurfaceColor,
            onSurface = TextPrimary,
            surfaceVariant = Color(0xFF1B1E27),
            onSurfaceVariant = TextSecondary,
            surfaceContainerLowest = Color(0xFF08090D),
            surfaceContainerLow = Color(0xFF0F1117),
            surfaceContainer = Color(0xFF12141B),
            surfaceContainerHigh = Color(0xFF171A22),
            surfaceContainerHighest = GlassColor,
            outline = Color(0x40FFFFFF),
            outlineVariant = BorderColor,
            error = ErrorColor,
            errorContainer = Color(0x33FF5C6C),
            onErrorContainer = Color(0xFFFFD9DD)
        )
    }
    MaterialTheme(
        colorScheme = scheme,
        typography = Typography,
        shapes = AppShapes,
        content = content
    )
}
