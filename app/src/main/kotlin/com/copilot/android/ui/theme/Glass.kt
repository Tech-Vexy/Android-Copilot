package com.copilot.android.ui.theme

import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush

/**
 * Soft diagonal gradient drawn behind glass surfaces so translucent cards,
 * panels and app bars have colour to refract — the foundation of the
 * glassmorphic look. Pair with `Color.Transparent` container colours.
 */
@Composable
fun Modifier.glassBackground(): Modifier = this.then(
    Modifier.background(
        Brush.linearGradient(
            0f to MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
            0.5f to MaterialTheme.colorScheme.surface,
            1f to MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.45f),
        )
    )
)

/** Translucent card colours that let the [glassBackground] show through. */
@Composable
fun glassCardColors() = androidx.compose.material3.CardDefaults.cardColors(
    containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f),
)

/** Faint hairline border that reads as a glass edge highlight. */
@Composable
fun glassBorderColor() = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
