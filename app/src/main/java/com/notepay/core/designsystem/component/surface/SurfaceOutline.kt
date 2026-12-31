package com.notepay.core.designsystem.component.surface

import androidx.compose.foundation.BorderStroke

/**
 * Resolve the border of a single surface without conflating decorative hairlines
 * with meaningful state indicators. Omit the decorative argument to suppress only
 * decoration. A semantic outline always takes precedence.
 */
internal fun chooseSurfaceOutline(
    decorative: BorderStroke? = null,
    semantic: BorderStroke? = null,
): BorderStroke? = semantic ?: decorative
