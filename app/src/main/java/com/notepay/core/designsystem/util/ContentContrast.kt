package com.notepay.core.designsystem.util

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance

internal const val NORMAL_TEXT_CONTRAST = 4.5f
internal const val CONTROL_ICON_CONTRAST = 3f

/** WCAG ratio after compositing the foreground; caller must supply the actual opaque background. */
internal fun Color.contrastOn(background: Color): Float {
    require(isSpecified && background.isSpecified && background.alpha == 1f)
    val foregroundLuminance = compositeOver(background).luminance()
    val backgroundLuminance = background.luminance()
    return (maxOf(foregroundLuminance, backgroundLuminance) + 0.05f) /
        (minOf(foregroundLuminance, backgroundLuminance) + 0.05f)
}

/**
 * Preserve a passing color, otherwise move toward an opaque high-contrast endpoint.
 * For WCAG AA ratios up to 4.5:1, one of black/white always passes on an opaque RGB background.
 * Keep a measured passing candidate, rather than asserting an unverified luminance separation.
 */
internal fun Color.readableOn(background: Color, ratio: Float = NORMAL_TEXT_CONTRAST): Color {
    require(ratio in 1f..NORMAL_TEXT_CONTRAST)
    if (contrastOn(background) >= ratio) return this
    val target = if (Color.Black.contrastOn(background) >= Color.White.contrastOn(background)) {
        Color.Black
    } else {
        Color.White
    }
    // Sample a few conservative, increasingly strong blends; verify the actual result.
    // The endpoint itself is the guaranteed AA fallback (no monotonicity assumption).
    for (step in 1..8) {
        val candidate = lerp(this, target, step / 8f)
        if (candidate.contrastOn(background) >= ratio) return candidate
    }
    return target
}

/** Paint the measured opaque fill itself, so contrast does not depend on an unseen image. */
internal fun Color.tintOnSurface(surface: Color, alpha: Float): Color {
    require(surface.isSpecified && surface.alpha == 1f && isSpecified && alpha in 0f..1f)
    return copy(alpha = alpha).compositeOver(surface)
}
