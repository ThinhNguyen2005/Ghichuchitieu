package com.notepay.core.designsystem.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Aesthetic traits layered on top of the active color scheme (inspired by morphe-manager's
 * ThemeTraits pattern). Components read values through [ThemeTraitsDefaults] rather than
 * branching on [LocalThemeTraits] directly so new overrides stay centralized in one place.
 */
@Immutable
data class ThemeTraits(
    val monochrome: Boolean = false,
    val colorAccents: Boolean = true,
    val outlines: Boolean = true,
    val blur: Boolean = true,
)

val LocalThemeTraits = staticCompositionLocalOf { ThemeTraits() }

/**
 * Adapters turning [ThemeTraits] into concrete drawing tokens while keeping default values
 * intact when no trait overrides them.
 */
object ThemeTraitsDefaults {
    private val traits: ThemeTraits
        @Composable @ReadOnlyComposable get() = LocalThemeTraits.current

    /** Whether decorative outlines on cards and sheets should be drawn. */
    @Composable
    @ReadOnlyComposable
    fun outlines(): Boolean = traits.outlines

    /** Whether floating chrome should blur underlying scrolling content. */
    @Composable
    @ReadOnlyComposable
    fun blur(): Boolean = traits.blur

    /** Returns a decorative [BorderStroke] or `null` when decorative outlines are disabled. */
    @Composable
    @ReadOnlyComposable
    fun outline(color: Color, width: Dp = 0.5.dp): BorderStroke? =
        if (traits.outlines) BorderStroke(width, color) else null

    /** Neutralizes per-item accents to the theme primary when monochrome/flat accents are active. */
    @Composable
    @ReadOnlyComposable
    fun accentColor(base: Color): Color =
        if (traits.monochrome || !traits.colorAccents) MaterialTheme.colorScheme.primary else base

    /** Flattens tinted surface fills to neutral Material containers in monochrome mode. */
    @Composable
    @ReadOnlyComposable
    fun surfaceColor(base: Color, selected: Boolean = false): Color {
        if (!traits.monochrome) return base
        val scheme = MaterialTheme.colorScheme
        return if (selected) scheme.primaryContainer else scheme.surfaceContainerHigh
    }
}
