package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private val DarkColorScheme = darkColorScheme(
    primary = SuiiBlue,
    onPrimary = Color.White,
    primaryContainer = Color(0xFF0E2A5C),
    onPrimaryContainer = Color(0xFFD5E5FF),
    secondary = SuiiCyan,
    onSecondary = Color(0xFF002026),
    secondaryContainer = Color(0xFF0D303A),
    onSecondaryContainer = Color(0xFFB5F5FF),
    tertiary = SuiiTeal,
    onTertiary = Color(0xFF00211A),
    tertiaryContainer = Color(0xFF0B352B),
    onTertiaryContainer = Color(0xFFB9F7E6),
    error = SuiiCoral,
    onError = Color.White,
    errorContainer = Color(0xFF471616),
    onErrorContainer = Color(0xFFFFDAD6),
    background = DarkBackground,
    onBackground = DarkOnSurface,
    surface = DarkSurface,
    onSurface = DarkOnSurface,
    surfaceVariant = DarkSurfaceVariant,
    onSurfaceVariant = DarkOnSurfaceMuted,
    outline = DarkOutline,
    outlineVariant = Color(0xFF1F2B47),
)

private val LightColorScheme = lightColorScheme(
    primary = SuiiBlue,
    onPrimary = Color.White,
    primaryContainer = SuiiBlueSoft,
    onPrimaryContainer = SuiiBlueDark,
    secondary = SuiiCyan,
    onSecondary = Color.White,
    secondaryContainer = SuiiCyanSoft,
    onSecondaryContainer = Color(0xFF004E5C),
    tertiary = SuiiTeal,
    onTertiary = Color.White,
    tertiaryContainer = SuiiTealSoft,
    onTertiaryContainer = Color(0xFF005240),
    error = SuiiCoral,
    onError = Color.White,
    errorContainer = SuiiCoralSoft,
    onErrorContainer = Color(0xFF7F1D1D),
    background = LightBackground,
    onBackground = LightOnSurface,
    surface = LightSurface,
    onSurface = LightOnSurface,
    surfaceVariant = LightSurfaceVariant,
    onSurfaceVariant = LightOnSurfaceMuted,
    outline = LightOutline,
    outlineVariant = Color(0xFFE6ECF5),
)

val SuiiShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun SuiiShareTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme
    MaterialTheme(
        colorScheme = colorScheme,
        typography = Typography,
        shapes = SuiiShapes,
        content = content,
    )
}
