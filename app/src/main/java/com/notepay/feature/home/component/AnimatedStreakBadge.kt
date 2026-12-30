package com.notepay.feature.home.component

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.notepay.R
import com.notepay.core.designsystem.component.effect.rememberAmbientAnimationActive
import com.notepay.core.designsystem.component.surface.AppSurfaceCard
import com.notepay.core.designsystem.theme.AppTheme
import com.notepay.core.designsystem.theme.StreakFlameCore
import com.notepay.core.navigation.rememberNotePayHaptic

/**
 * Animated TopBar streak capsule powered by [AppSurfaceCard] with a multi-layered Bézier
 * flame ([AnimatedFlameMark]), bounded shimmer sweep, and lifecycle-aware motion.
 */
@Composable
internal fun AnimatedStreakBadge(
    streakDays: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tier = streakTierFor(streakDays)
    val animationActive = rememberAmbientAnimationActive()
    val performHaptic = rememberNotePayHaptic()
    val motion = rememberStreakMotionValues(tier = tier, animationActive = animationActive)
    val flameColor = streakFlameTint(tier)
    val isLight = AppTheme.colors.isLight
    val baseSurface = AppTheme.colors.surface.copy(alpha = if (isLight) 0.95f else 0.90f)
    val daysLabel = pluralStringResource(R.plurals.home_streak_days, streakDays, streakDays)
    val streakCd = stringResource(R.string.home_streak_cd)

    val pillBorderBrush = remember(flameColor, isLight, tier) {
        val leftAlpha = when (tier) {
            StreakTier.SPARK -> if (isLight) 0.38f else 0.45f
            StreakTier.BLAZE -> if (isLight) 0.50f else 0.58f
            StreakTier.INFERNO -> if (isLight) 0.65f else 0.75f
        }
        val rightAlpha = if (isLight) 0.16f else 0.22f
        Brush.horizontalGradient(
            colors = listOf(
                flameColor.copy(alpha = leftAlpha),
                StreakFlameCore.copy(alpha = rightAlpha),
            ),
        )
    }
    val medallionBrush = remember(flameColor, isLight) {
        Brush.radialGradient(
            colors = listOf(
                StreakFlameCore.copy(alpha = if (isLight) 0.28f else 0.32f),
                flameColor.copy(alpha = if (isLight) 0.14f else 0.20f),
            ),
        )
    }

    Box(
        modifier = modifier.defaultMinSize(minHeight = AppTheme.dimensions.minTouchTarget),
        contentAlignment = Alignment.Center,
    ) {
        AppSurfaceCard(
            onClick = {
                performHaptic(HapticFeedbackType.TextHandleMove)
                onClick()
            },
            shape = AppTheme.shapes.capsule,
            containerColor = baseSurface,
            border = BorderStroke(1.dp, pillBorderBrush),
            elevated = false,
            useShadow = true,
            modifier = Modifier.semantics(mergeDescendants = true) {
                contentDescription = "$streakCd: $daysLabel"
            },
        ) {
            Row(
                modifier = Modifier
                    .drawWithCache {
                        val washBrush = Brush.horizontalGradient(
                            colors = listOf(
                                flameColor.copy(alpha = if (isLight) 0.16f else 0.22f),
                                StreakFlameCore.copy(alpha = if (isLight) 0.06f else 0.08f),
                                Color.Transparent,
                            ),
                            startX = 0f,
                            endX = size.width * 0.85f,
                        )
                        val shimmerWidth = size.width * 0.42f
                        val shimmerBrush = Brush.linearGradient(
                            colors = listOf(
                                Color.Transparent,
                                StreakFlameCore.copy(alpha = if (isLight) 0.20f else 0.16f),
                                Color.Transparent,
                            ),
                            start = Offset.Zero,
                            end = Offset(shimmerWidth, size.height),
                        )
                        onDrawWithContent {
                            drawRect(brush = washBrush)
                            drawContent()
                            if (tier != StreakTier.SPARK && animationActive) {
                                val progress = motion.shimmerProgress.value
                                if (progress in -0.4f..1.4f) {
                                    val left = progress * (size.width + shimmerWidth) - shimmerWidth
                                    translate(left = left) {
                                        drawRect(
                                            brush = shimmerBrush,
                                            size = Size(shimmerWidth, size.height),
                                        )
                                    }
                                }
                            }
                        }
                    }
                    .padding(start = 6.dp, end = 12.dp, top = 5.dp, bottom = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(medallionBrush)
                        .border(
                            width = 0.75.dp,
                            color = flameColor.copy(alpha = if (isLight) 0.32f else 0.42f),
                            shape = CircleShape,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    AnimatedFlameMark(
                        tier = tier,
                        flameColor = flameColor,
                        motion = motion,
                        animate = animationActive,
                        iconSize = 20.dp,
                    )
                }

                AnimatedContent(
                    targetState = daysLabel,
                    transitionSpec = {
                        if (!animationActive) {
                            EnterTransition.None togetherWith ExitTransition.None
                        } else {
                            fadeIn(animationSpec = tween(200)) togetherWith fadeOut(animationSpec = tween(150))
                        }
                    },
                    label = "streak-days-text",
                ) { text ->
                    Text(
                        text = text,
                        style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                        fontWeight = FontWeight.Bold,
                        color = AppTheme.colors.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
