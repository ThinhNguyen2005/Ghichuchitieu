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

private const val SEPARATION_SEARCH_STEPS = 16

/**
 * Pure helper pushing [this] color away from [background] in luminance if their luminance gap is
 * below [minSeparation], keeping badges and controls legible on arbitrary wallet swatch colors.
 *
 * Uses monotonic binary search along `lerp(this, target, t)` so the threshold holds reliably
 * regardless of the color space used by Compose's [lerp] (e.g., Oklab vs sRGB).
 */
fun Color.ensureMinSeparation(
    background: Color,
    minSeparation: Float = DEFAULT_MIN_SEPARATION,
): Color {
    val required = minSeparation.coerceIn(0f, 1f)
    val bgLum = background.luminance()
    if (abs(luminance() - bgLum) >= required) return this
    val moveBrighter = bgLum <= 0.5f
    val target = if (moveBrighter) Color.White else Color.Black
    val targetDelta = if (moveBrighter) target.luminance() - bgLum else bgLum - target.luminance()
    if (targetDelta < required) return target

    var low = 0f
    var high = 1f
    repeat(SEPARATION_SEARCH_STEPS) {
        val mid = (low + high) * 0.5f
        val candidateLum = lerp(this, target, mid).luminance()
        val achieved = if (moveBrighter) {
            candidateLum - bgLum >= required
        } else {
            bgLum - candidateLum >= required
        }
        if (achieved) high = mid else low = mid
    }
    return lerp(this, target, high)
}

/** Returns this color separated from [LocalCardBackground] when rendered inside a card. */
@Composable
@ReadOnlyComposable
fun Color.distinctFromCard(minSeparation: Float = DEFAULT_MIN_SEPARATION): Color {
    val cardBg = LocalCardBackground.current ?: return this
    return ensureMinSeparation(background = cardBg, minSeparation = minSeparation)
}
