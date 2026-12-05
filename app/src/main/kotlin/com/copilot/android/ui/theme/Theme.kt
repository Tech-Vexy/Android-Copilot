package com.copilot.android.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

// Aurora palette — deep indigo brand with violet/cyan accents
private val Indigo = Color(0xFF4F46E5)
private val IndigoDark = Color(0xFFA5B4FC)
private val Violet = Color(0xFF7C3AED)
private val VioletDark = Color(0xFFC4B5FD)
private val Cyan = Color(0xFF0891B2)
private val CyanDark = Color(0xFF67E8F9)
private val SurfaceLight = Color(0xFFF7F7FC)
private val SurfaceDark = Color(0xFF0D0F1C)

private val LightColorScheme = lightColorScheme(
    primary = Indigo,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE0E7FF),
    onPrimaryContainer = Color(0xFF1E1B4B),
    secondary = Violet,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFEDE9FE),
    onSecondaryContainer = Color(0xFF2E1065),
    tertiary = Cyan,
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFCFFAFE),
    onTertiaryContainer = Color(0xFF083344),
    error = Color(0xFFDC2626),
    surface = SurfaceLight,
    onSurface = Color(0xFF1B1E2E),
    surfaceVariant = Color(0xFFE8E9F5),
    onSurfaceVariant = Color(0xFF44475F),
    outline = Color(0xFF8B8FA8),
    outlineVariant = Color(0xFFD5D7E8),
    background = SurfaceLight,
)

private val DarkColorScheme = darkColorScheme(
    primary = IndigoDark,
    onPrimary = Color(0xFF1E1B4B),
    primaryContainer = Color(0xFF312E81),
    onPrimaryContainer = Color(0xFFE0E7FF),
    secondary = VioletDark,
    onSecondary = Color(0xFF2E1065),
    secondaryContainer = Color(0xFF4C1D95),
    onSecondaryContainer = Color(0xFFEDE9FE),
    tertiary = CyanDark,
    onTertiary = Color(0xFF083344),
    tertiaryContainer = Color(0xFF155E75),
    onTertiaryContainer = Color(0xFFCFFAFE),
    error = Color(0xFFFCA5A5),
    surface = SurfaceDark,
    onSurface = Color(0xFFE6E8F5),
    surfaceVariant = Color(0xFF1C2033),
    onSurfaceVariant = Color(0xFFB9BDCF),
    outline = Color(0xFF5C6079),
    outlineVariant = Color(0xFF2A2E45),
    background = SurfaceDark,
)

@Composable
fun AndroidCopilotTheme(
    themeMode: String = "system",
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit,
) {
    val darkTheme = when (themeMode) {
        "light" -> false
        "dark" -> true
        else -> isSystemInDarkTheme()
    }
    val colorScheme = when {
        dynamicColor && darkTheme -> dynamicDarkColorScheme(LocalContext.current)
        dynamicColor && !darkTheme -> dynamicLightColorScheme(LocalContext.current)
        darkTheme -> DarkColorScheme
        else -> LightColorScheme
    }

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window
            window?.statusBarColor = Color.Transparent.toArgb()
            WindowCompat.getInsetsController(window ?: return@SideEffect, view)
                .isAppearanceLightStatusBars = !darkTheme
        }
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = CopilotTypography,
        content = content,
    )
}
