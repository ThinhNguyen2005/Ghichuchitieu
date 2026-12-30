package com.notepay.core.designsystem.component.surface

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.notepay.core.designsystem.component.effect.iosCardShadow
import com.notepay.core.designsystem.theme.AppTheme
import com.notepay.core.navigation.notePayPressScale

/**
 * Reusable NotePay surface card primitive consolidating shape, hairline border (via [CardBorder]),
 * dual-layer iOS shadow (always applied before [Surface]'s internal clip), [LocalCardBackground],
 * accessibility [role] when clickable (default [Role.Button]), and tactile press-scale feedback.
 */
@Composable
fun AppSurfaceCard(
    modifier: Modifier = Modifier,
    containerColor: Color = AppTheme.colors.surface,
    contentColor: Color = AppTheme.colors.textPrimary,
    shape: Shape = AppTheme.shapes.corner24,
    border: BorderStroke? = CardBorder.neutral,
    elevated: Boolean = false,
    useShadow: Boolean = true,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    animatePress: Boolean = onClick != null,
    role: Role? = Role.Button,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val cardModifier = modifier
        .then(if (useShadow) Modifier.iosCardShadow(shape = shape, elevated = elevated) else Modifier)
        .then(
            if (onClick != null && role != null) {
                Modifier.semantics { this.role = role }
            } else {
                Modifier
            },
        )
        .then(
            if (animatePress && onClick != null) {
                Modifier.notePayPressScale(interactionSource, enabled = enabled)
            } else {
                Modifier
            },
        )

    val cardContent: @Composable () -> Unit = {
        CompositionLocalProvider(LocalCardBackground provides containerColor) {
            Column(
                modifier = Modifier.padding(contentPadding),
                content = content,
            )
        }
    }

    if (onClick != null) {
        Surface(
            onClick = onClick,
            enabled = enabled,
            interactionSource = interactionSource,
            shape = shape,
            color = containerColor,
            contentColor = contentColor,
            border = border,
            modifier = cardModifier,
            content = cardContent,
        )
    } else {
        Surface(
            shape = shape,
            color = containerColor,
            contentColor = contentColor,
            border = border,
            modifier = cardModifier,
            content = cardContent,
        )
    }
}
