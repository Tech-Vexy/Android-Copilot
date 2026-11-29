package com.copilot.android.ui.theme

import android.app.Activity
import android.os.Build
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

// Copilot brand palette
private val CopilotBlue = Color(0xFF1A73E8)
private val CopilotBlueDark = Color(0xFF82B4FF)
private val CopilotGreen = Color(0xFF1E8E3E)
private val CopilotGreenDark = Color(0xFF81C995)
private val CopilotSurface = Color(0xFFF8FAFE)
private val CopilotSurfaceDark = Color(0xFF1C1B1F)

private val LightColorScheme = lightColorScheme(
    primary = CopilotBlue,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD3E4FF),
    onPrimaryContainer = Color(0xFF001B4D),
    secondary = Color(0xFF535F70),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFD7E3F8),
    onSecondaryContainer = Color(0xFF101C2B),
    tertiary = CopilotGreen,
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFB6F2C5),
    onTertiaryContainer = Color(0xFF002110),
    error = Color(0xFFD32F2F),
    surface = CopilotSurface,
    onSurface = Color(0xFF1C1B1F),
    background = CopilotSurface,
)

private val DarkColorScheme = darkColorScheme(
    primary = CopilotBlueDark,
    onPrimary = Color(0xFF002B73),
    primaryContainer = Color(0xFF1555A2),
    onPrimaryContainer = Color(0xFFD3E4FF),
    secondary = Color(0xFFBBC7DA),
    onSecondary = Color(0xFF253140),
    secondaryContainer = Color(0xFF3B4858),
    onSecondaryContainer = Color(0xFFD7E3F8),
    tertiary = CopilotGreenDark,
    onTertiary = Color(0xFF003919),
    tertiaryContainer = Color(0xFF00531E),
    onTertiaryContainer = Color(0xFFB6F2C5),
    error = Color(0xFFEF9A9A),
    surface = CopilotSurfaceDark,
    onSurface = Color(0xFFE6E1E5),
    background = CopilotSurfaceDark,
)

@Composable
fun AndroidCopilotTheme(
    themeMode: String = "system",
    dynamicColor: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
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
            window?.statusBarColor = colorScheme.primary.toArgb()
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
