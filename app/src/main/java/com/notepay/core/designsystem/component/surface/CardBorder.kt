package com.notepay.core.designsystem.component.surface

import androidx.compose.foundation.BorderStroke
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.notepay.core.designsystem.theme.AppTheme
import com.notepay.core.designsystem.theme.ThemeTraitsDefaults

/**
 * Distinguishes decorative card hairlines ([of], toggleable via `ThemeTraits.outlines`) from
 * semantic state borders ([state], always visible for selected/error/warning feedback).
 */
object CardBorder {
    val Width: Dp = 0.5.dp
    private const val TINTED_ALPHA = 0.28f

    @Composable
    @ReadOnlyComposable
    fun of(color: Color, width: Dp = Width): BorderStroke? =
        ThemeTraitsDefaults.outline(color = color, width = width)

    /** State border that remains visible regardless of decorative outline settings. */
    fun state(color: Color, width: Dp = 1.dp): BorderStroke = BorderStroke(width, color)

    val neutral: BorderStroke?
        @Composable @ReadOnlyComposable get() = of(AppTheme.colors.hairline)

    @Composable
    @ReadOnlyComposable
    fun tinted(accent: Color): BorderStroke? = of(accent.copy(alpha = TINTED_ALPHA))
}

/**
 * Draws [border] along the top and sides of a bottom-anchored [shape], clipping out the bottom
 * edge so no hairline runs flush along the bottom of the display.
 */
fun Modifier.sheetBorder(border: BorderStroke?, shape: Shape): Modifier {
    if (border == null) return this
    return drawWithCache {
        val strokeWidth = border.width.toPx()
        val inset = strokeWidth / 2f
        val path = Path().apply {
            addOutline(
                shape.createOutline(
                    Size(
                        width = (size.width - strokeWidth).coerceAtLeast(0f),
                        height = (size.height - strokeWidth).coerceAtLeast(0f),
                    ),
                    layoutDirection,
                    this@drawWithCache,
                ),
            )
            translate(Offset(inset, inset))
        }
        onDrawWithContent {
            drawContent()
            clipRect(bottom = (size.height - strokeWidth).coerceAtLeast(0f)) {
                drawPath(path = path, brush = border.brush, style = Stroke(strokeWidth))
            }
        }
    }
}
