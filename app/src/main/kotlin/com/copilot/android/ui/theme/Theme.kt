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

// Android Robot-inspired brand palette
private val CopilotGreen = Color(0xFF168A55)
private val CopilotGreenDark = Color(0xFF79D6A0)
private val CopilotBlue = Color(0xFF1A73E8)
private val CopilotBlueDark = Color(0xFF82B4FF)
private val CopilotSurface = Color(0xFFF6FAF7)
private val CopilotSurfaceDark = Color(0xFF141B16)

private val LightColorScheme = lightColorScheme(
    primary = CopilotGreen,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFC9F2D9),
    onPrimaryContainer = Color(0xFF062D1B),
    secondary = Color(0xFF4A5F53),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFDCE9DF),
    onSecondaryContainer = Color(0xFF14251B),
    tertiary = CopilotBlue,
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFD7E6FF),
    onTertiaryContainer = Color(0xFF112B53),
    error = Color(0xFFD32F2F),
    surface = CopilotSurface,
    onSurface = Color(0xFF1C1B1F),
    background = CopilotSurface,
)

private val DarkColorScheme = darkColorScheme(
    primary = CopilotGreenDark,
    onPrimary = Color(0xFF003823),
    primaryContainer = Color(0xFF145333),
    onPrimaryContainer = Color(0xFFC9F2D9),
    secondary = Color(0xFFB9CBBE),
    onSecondary = Color(0xFF24352A),
    secondaryContainer = Color(0xFF35483A),
    onSecondaryContainer = Color(0xFFDCE9DF),
    tertiary = CopilotBlueDark,
    onTertiary = Color(0xFF092C5F),
    tertiaryContainer = Color(0xFF17447C),
    onTertiaryContainer = Color(0xFFD7E6FF),
    error = Color(0xFFEF9A9A),
    surface = CopilotSurfaceDark,
    onSurface = Color(0xFFE2E9E3),
    background = CopilotSurfaceDark,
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
