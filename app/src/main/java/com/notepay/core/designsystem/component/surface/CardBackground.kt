package com.notepay.core.designsystem.component.surface

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import kotlin.math.abs

/**
 * Provides the fill color of the enclosing [AppSurfaceCard] so nested badges or chips on
 * user-tinted surfaces (such as custom wallet cards) can maintain visual separation.
 */
val LocalCardBackground = compositionLocalOf<Color?> { null }

private const val DEFAULT_MIN_SEPARATION = 0.15f

/**
 * Pure helper pushing [this] color away from [background] in luminance if their luminance gap is
 * below [minSeparation], keeping badges and controls legible on arbitrary wallet swatch colors.
 */
fun Color.ensureMinSeparation(
    background: Color,
    minSeparation: Float = DEFAULT_MIN_SEPARATION,
): Color {
    val bgLum = background.luminance()
    val fgLum = luminance()
    if (abs(fgLum - bgLum) >= minSeparation) return this
    val target = if (bgLum > 0.5f) Color.Black else Color.White
    val deficit = (minSeparation - abs(fgLum - bgLum)).coerceIn(0f, 1f)
    val fraction = (deficit * 2.2f).coerceIn(0.18f, 0.75f)
    return lerp(this, target, fraction)
}

/** Returns this color separated from [LocalCardBackground] when rendered inside a card. */
@Composable
@ReadOnlyComposable
fun Color.distinctFromCard(minSeparation: Float = DEFAULT_MIN_SEPARATION): Color {
    val cardBg = LocalCardBackground.current ?: return this
    return ensureMinSeparation(background = cardBg, minSeparation = minSeparation)
}
