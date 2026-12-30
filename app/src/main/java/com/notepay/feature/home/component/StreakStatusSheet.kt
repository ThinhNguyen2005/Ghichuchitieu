package com.notepay.feature.home.component

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.notepay.R
import com.notepay.core.designsystem.component.effect.NotePayModalBottomSheet
import com.notepay.core.designsystem.component.effect.rememberAmbientAnimationActive
import com.notepay.core.designsystem.component.surface.AppSurfaceCard
import com.notepay.core.designsystem.theme.AppTheme
import com.notepay.core.designsystem.theme.StreakFlameCore

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun StreakStatusSheet(
    streakDays: Int,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val tier = streakTierFor(streakDays)
    val animationActive = rememberAmbientAnimationActive()
    val motion = rememberStreakMotionValues(tier = tier, animationActive = animationActive)
    val flameColor = streakFlameTint(tier)
    val isLight = AppTheme.colors.isLight

    val tierTitleRes = when (tier) {
        StreakTier.SPARK -> R.string.home_streak_tier_spark
        StreakTier.BLAZE -> R.string.home_streak_tier_blaze
        StreakTier.INFERNO -> R.string.home_streak_tier_inferno
    }
    val tierDescRes = when (tier) {
        StreakTier.SPARK -> R.string.home_streak_desc_spark
        StreakTier.BLAZE -> R.string.home_streak_desc_blaze
        StreakTier.INFERNO -> R.string.home_streak_desc_inferno
    }
    val milestoneText = when {
        streakDays < 3 -> stringResource(R.string.home_streak_next_milestone, 3 - streakDays, 3)
        streakDays < 7 -> stringResource(R.string.home_streak_next_milestone, 7 - streakDays, 7)
        else -> stringResource(R.string.home_streak_max_milestone)
    }

    NotePayModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp)
                .padding(bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = stringResource(R.string.home_streak_sheet_title),
                style = AppTheme.typography.titleLarge,
                color = AppTheme.colors.textPrimary,
                modifier = Modifier.semantics { heading() },
            )

            Box(
                modifier = Modifier
                    .size(88.dp)
                    .drawWithCache {
                        val outerGlow = Brush.radialGradient(
                            colors = listOf(
                                StreakFlameCore.copy(alpha = if (isLight) 0.30f else 0.35f),
                                flameColor.copy(alpha = if (isLight) 0.14f else 0.18f),
                                Color.Transparent,
                            ),
                        )
                        val ringStroke = Stroke(width = 1.25.dp.toPx())
                        onDrawBehind {
                            drawCircle(brush = outerGlow)
                            drawCircle(
                                color = flameColor.copy(alpha = 0.35f),
                                radius = size.minDimension * 0.42f,
                                style = ringStroke,
                            )
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                AnimatedFlameMark(
                    tier = tier,
                    flameColor = flameColor,
                    motion = motion,
                    animate = animationActive,
                    iconSize = 52.dp,
                )
            }

            Text(
                text = pluralStringResource(R.plurals.home_streak_days, streakDays, streakDays),
                style = AppTheme.typography.displaySerif.copy(fontFeatureSettings = "tnum"),
                color = AppTheme.colors.textPrimary,
            )

            Surface(
                shape = AppTheme.shapes.capsule,
                color = flameColor.copy(alpha = if (isLight) 0.14f else 0.20f),
                border = BorderStroke(0.75.dp, flameColor.copy(alpha = 0.40f)),
            ) {
                Text(
                    text = stringResource(tierTitleRes),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = flameColor,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }

            Text(
                text = stringResource(tierDescRes),
                style = MaterialTheme.typography.bodyMedium,
                color = AppTheme.colors.textSecondary,
                textAlign = TextAlign.Center,
            )

            StreakMilestoneProgressCard(
                streakDays = streakDays,
                flameColor = flameColor,
                milestoneText = milestoneText,
            )

            OutlinedButton(
                onClick = onDismiss,
                shape = AppTheme.shapes.capsule,
                border = BorderStroke(1.dp, AppTheme.colors.borderStrong),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = AppTheme.colors.surfaceRaised,
                    contentColor = AppTheme.colors.textPrimary,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = AppTheme.dimensions.minTouchTarget),
            ) {
                Text(
                    text = stringResource(R.string.action_close),
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun StreakMilestoneProgressCard(
    streakDays: Int,
    flameColor: Color,
    milestoneText: String,
) {
    val progressFraction = (streakDays.coerceIn(0, 7) / 7f)
    val trackColor = AppTheme.colors.hairline
    val milestones = remember {
        listOf(
            1 to R.string.home_streak_tier_spark,
            3 to R.string.home_streak_tier_blaze,
            7 to R.string.home_streak_tier_inferno,
        )
    }

    AppSurfaceCard(
        shape = AppTheme.shapes.corner20,
        containerColor = AppTheme.colors.surfaceSunken,
        border = BorderStroke(0.5.dp, AppTheme.colors.hairline),
        useShadow = false,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                milestones.forEach { (targetDays, labelRes) ->
                    val reached = streakDays >= targetDays
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(26.dp)
                                .clip(CircleShape)
                                .background(
                                    if (reached) flameColor else AppTheme.colors.surface,
                                )
                                .border(
                                    width = 1.dp,
                                    color = if (reached) flameColor else AppTheme.colors.hairline,
                                    shape = CircleShape,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (reached) {
                                Icon(
                                    imageVector = Icons.Rounded.Check,
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier = Modifier.size(15.dp),
                                )
                            } else {
                                Text(
                                    text = targetDays.toString(),
                                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                    fontWeight = FontWeight.Bold,
                                    color = AppTheme.colors.textSecondary,
                                )
                            }
                        }
                        Text(
                            text = pluralStringResource(R.plurals.home_streak_days, targetDays, targetDays),
                            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                            fontWeight = if (reached) FontWeight.Bold else FontWeight.Medium,
                            color = if (reached) AppTheme.colors.textPrimary else AppTheme.colors.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = stringResource(labelRes),
                            style = MaterialTheme.typography.labelMedium,
                            color = if (reached) flameColor else AppTheme.colors.textMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }

            Spacer(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .drawWithCache {
                        val corner = CornerRadius(size.height / 2f, size.height / 2f)
                        val fillWidth = (size.width * progressFraction).coerceAtLeast(size.height)
                        val fillBrush = Brush.horizontalGradient(
                            colors = listOf(StreakFlameCore, flameColor),
                            startX = 0f,
                            endX = fillWidth.coerceAtLeast(1f),
                        )
                        onDrawBehind {
                            drawRoundRect(
                                color = trackColor,
                                cornerRadius = corner,
                            )
                            if (streakDays > 0) {
                                drawRoundRect(
                                    brush = fillBrush,
                                    size = Size(fillWidth, size.height),
                                    cornerRadius = corner,
                                )
                            }
                        }
                    },
            )

            Spacer(modifier = Modifier.height(2.dp))

            Text(
                text = milestoneText,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = AppTheme.colors.textPrimary,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
