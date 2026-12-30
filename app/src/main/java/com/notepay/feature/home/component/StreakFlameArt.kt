package com.notepay.feature.home.component

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.unit.Dp
import com.notepay.core.designsystem.theme.AppTheme
import com.notepay.core.designsystem.theme.StreakBlazeFlame
import com.notepay.core.designsystem.theme.StreakFlameBlaze
import com.notepay.core.designsystem.theme.StreakFlameCore
import com.notepay.core.designsystem.theme.StreakFlameInferno
import com.notepay.core.designsystem.theme.StreakFlameMidAmber
import com.notepay.core.designsystem.theme.StreakFlameSpark
import com.notepay.core.designsystem.theme.StreakFlameWhiteCore
import com.notepay.core.designsystem.theme.StreakInfernoDarkFlame
import com.notepay.core.designsystem.theme.StreakInfernoFlame
import com.notepay.core.designsystem.theme.StreakSparkFlame
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

internal enum class StreakTier {
    SPARK,
    BLAZE,
    INFERNO,
}

internal fun streakTierFor(days: Int): StreakTier = when {
    days >= 7 -> StreakTier.INFERNO
    days >= 3 -> StreakTier.BLAZE
    else -> StreakTier.SPARK
}

internal data class StreakMotionValues(
    val dancePhase: State<Float>,
    val pulse: State<Float>,
    val emberPhase: State<Float>,
    val shimmerProgress: State<Float>,
)

/**
 * Returns animated motion values when [animationActive] is true (reduced-motion off AND
 * lifecycle at least STARTED); otherwise returns frozen static states so no infinite ticker runs.
 */
@Composable
internal fun rememberStreakMotionValues(
    tier: StreakTier,
    animationActive: Boolean,
): StreakMotionValues {
    if (!animationActive) {
        return remember {
            StreakMotionValues(
                dancePhase = mutableFloatStateOf(0.15f),
                pulse = mutableFloatStateOf(0.5f),
                emberPhase = mutableFloatStateOf(0f),
                shimmerProgress = mutableFloatStateOf(-1f),
            )
        }
    }

    val transition = rememberInfiniteTransition(label = "streak-flame")
    val cycleMs = when (tier) {
        StreakTier.SPARK -> 1800
        StreakTier.BLAZE -> 1450
        StreakTier.INFERNO -> 1150
    }
    val dancePhase = transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = cycleMs, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "streak-dance-phase",
    )
    val pulse = transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = (cycleMs * 0.65f).toInt(), easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "streak-pulse",
    )
    val emberPhase = transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1900, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "streak-ember",
    )
    val shimmerProgress = transition.animateFloat(
        initialValue = -0.4f,
        targetValue = 1.4f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 3600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "streak-shimmer",
    )
    return StreakMotionValues(
        dancePhase = dancePhase,
        pulse = pulse,
        emberPhase = emberPhase,
        shimmerProgress = shimmerProgress,
    )
}

@Composable
internal fun streakFlameTint(tier: StreakTier): Color {
    val isDark = !AppTheme.colors.isLight
    return when (tier) {
        StreakTier.SPARK -> StreakSparkFlame
        StreakTier.BLAZE -> StreakBlazeFlame
        StreakTier.INFERNO -> if (isDark) StreakInfernoDarkFlame else StreakInfernoFlame
    }
}

/**
 * Custom 3-layer organic Bézier flame drawn entirely in the Draw phase.
 * Caches [Path] and [Brush] instances in [drawWithCache] so zero allocations occur per animation frame.
 */
@Composable
internal fun AnimatedFlameMark(
    tier: StreakTier,
    flameColor: Color,
    motion: StreakMotionValues,
    animate: Boolean,
    iconSize: Dp,
    modifier: Modifier = Modifier,
) {
    val outerPath = remember { Path() }
    val midPath = remember { Path() }
    val corePath = remember { Path() }

    val baseOuterColor = when (tier) {
        StreakTier.SPARK -> StreakFlameSpark
        StreakTier.BLAZE -> StreakFlameBlaze
        StreakTier.INFERNO -> StreakFlameInferno
    }

    Spacer(
        modifier = modifier
            .size(iconSize)
            .drawWithCache {
                val w = size.width
                val h = size.height
                val haloBaseRadius = (w * 0.48f).coerceAtLeast(1f)
                val haloCenter = Offset(w * 0.5f, h * 0.56f)
                val haloBrush = Brush.radialGradient(
                    colors = listOf(
                        flameColor.copy(alpha = 0.26f),
                        StreakFlameCore.copy(alpha = 0.12f),
                        Color.Transparent,
                    ),
                    center = haloCenter,
                    radius = haloBaseRadius,
                )
                val outerBrush = Brush.verticalGradient(
                    colors = listOf(baseOuterColor, flameColor, baseOuterColor),
                    startY = h * 0.07f,
                    endY = h * 0.92f,
                )
                val midBrush = Brush.verticalGradient(
                    colors = listOf(StreakFlameCore, StreakFlameMidAmber, flameColor),
                    startY = h * 0.24f,
                    endY = h * 0.89f,
                )
                val coreBrush = Brush.verticalGradient(
                    colors = listOf(StreakFlameWhiteCore, Color.White, StreakFlameCore),
                    startY = h * 0.48f,
                    endY = h * 0.87f,
                )

                onDrawBehind {
                    val phaseAngle = (motion.dancePhase.value * 2f * PI).toFloat()
                    val pulseVal = motion.pulse.value

                    val sway = if (animate) sin(phaseAngle) else 0f
                    val secondarySway = if (animate) cos(phaseAngle * 1.35f) else 0f
                    val heightPulse = if (animate) (pulseVal - 0.5f) * 0.055f else 0f

                    val haloScale = 1f + heightPulse * 0.8f
                    scale(scaleX = haloScale, scaleY = haloScale, pivot = haloCenter) {
                        drawCircle(
                            brush = haloBrush,
                            radius = haloBaseRadius,
                            center = haloCenter,
                        )
                    }

                    if (animate) {
                        drawRisingEmbers(
                            tier = tier,
                            emberPhase = motion.emberPhase.value,
                            flameColor = flameColor,
                        )
                    }

                    drawFlameLayers(
                        outerPath = outerPath,
                        midPath = midPath,
                        corePath = corePath,
                        sway = sway,
                        secondarySway = secondarySway,
                        heightPulse = heightPulse,
                        outerBrush = outerBrush,
                        midBrush = midBrush,
                        coreBrush = coreBrush,
                    )
                }
            },
    )
}

@Suppress("LongParameterList")
private fun DrawScope.drawFlameLayers(
    outerPath: Path,
    midPath: Path,
    corePath: Path,
    sway: Float,
    secondarySway: Float,
    heightPulse: Float,
    outerBrush: Brush,
    midBrush: Brush,
    coreBrush: Brush,
) {
    val w = size.width
    val h = size.height
    val baseX = w * 0.50f
    val baseY = h * 0.92f
    val mainTipX = w * (0.48f + sway * 0.055f)
    val mainTipY = h * (0.07f - heightPulse)

    buildOuterFlamePath(
        path = outerPath,
        w = w,
        h = h,
        baseX = baseX,
        baseY = baseY,
        mainTipX = mainTipX,
        mainTipY = mainTipY,
        sway = sway,
        secondarySway = secondarySway,
        heightPulse = heightPulse,
    )
    drawPath(path = outerPath, brush = outerBrush)

    val midTipX = w * (0.49f - secondarySway * 0.04f)
    val midTipY = h * (0.24f - heightPulse * 0.65f)
    val midBaseY = h * 0.89f
    buildMidFlamePath(
        path = midPath,
        w = w,
        h = h,
        baseX = baseX,
        midBaseY = midBaseY,
        midTipX = midTipX,
        midTipY = midTipY,
        sway = sway,
        secondarySway = secondarySway,
    )
    drawPath(path = midPath, brush = midBrush)

    val coreTipX = w * (0.50f + sway * 0.025f)
    val coreTipY = h * (0.48f - heightPulse * 0.45f)
    val coreBaseY = h * 0.87f
    corePath.reset()
    corePath.moveTo(baseX, coreBaseY)
    corePath.cubicTo(w * 0.35f, h * 0.85f, w * 0.36f, h * 0.63f, coreTipX, coreTipY)
    corePath.cubicTo(w * 0.64f, h * 0.63f, w * 0.65f, h * 0.85f, baseX, coreBaseY)
    corePath.close()

    drawPath(path = corePath, brush = coreBrush)
}

@Suppress("LongParameterList")
private fun buildOuterFlamePath(
    path: Path,
    w: Float,
    h: Float,
    baseX: Float,
    baseY: Float,
    mainTipX: Float,
    mainTipY: Float,
    sway: Float,
    secondarySway: Float,
    heightPulse: Float,
) {
    val leftTongueX = w * (0.19f + secondarySway * 0.025f)
    val leftTongueY = h * (0.37f + heightPulse * 0.35f)
    val rightTongueX = w * (0.81f + secondarySway * 0.03f)
    val rightTongueY = h * (0.27f - heightPulse * 0.35f)

    path.reset()
    path.moveTo(baseX, baseY)
    path.cubicTo(w * 0.20f, h * 0.91f, w * 0.09f, h * 0.64f, leftTongueX, leftTongueY)
    path.cubicTo(w * 0.22f, h * 0.47f, w * 0.30f, h * 0.50f, w * (0.33f + sway * 0.02f), h * 0.43f)
    path.cubicTo(w * (0.36f + sway * 0.03f), h * 0.27f, w * (0.41f + sway * 0.045f), h * 0.16f, mainTipX, mainTipY)
    path.cubicTo(w * (0.58f + sway * 0.04f), h * 0.18f, w * (0.63f + sway * 0.025f), h * 0.35f, w * (0.66f + secondarySway * 0.02f), h * 0.43f)
    path.cubicTo(w * 0.70f, h * 0.39f, w * 0.76f, h * 0.33f, rightTongueX, rightTongueY)
    path.cubicTo(w * 0.92f, h * 0.54f, w * 0.82f, h * 0.91f, baseX, baseY)
    path.close()
}

@Suppress("LongParameterList")
private fun buildMidFlamePath(
    path: Path,
    w: Float,
    h: Float,
    baseX: Float,
    midBaseY: Float,
    midTipX: Float,
    midTipY: Float,
    sway: Float,
    secondarySway: Float,
) {
    path.reset()
    path.moveTo(baseX, midBaseY)
    path.cubicTo(w * 0.27f, h * 0.87f, w * 0.22f, h * 0.58f, midTipX, midTipY)
    path.cubicTo(w * 0.58f, h * 0.36f, w * 0.60f, h * 0.49f, w * (0.64f + sway * 0.02f), h * 0.52f)
    path.cubicTo(w * 0.69f, h * 0.47f, w * 0.73f, h * 0.43f, w * (0.74f + secondarySway * 0.02f), h * 0.46f)
    path.cubicTo(w * 0.80f, h * 0.65f, w * 0.73f, h * 0.87f, baseX, midBaseY)
    path.close()
}

private fun DrawScope.drawRisingEmbers(
    tier: StreakTier,
    emberPhase: Float,
    flameColor: Color,
) {
    val w = size.width
    val h = size.height
    val count = when (tier) {
        StreakTier.SPARK -> 1
        StreakTier.BLAZE -> 2
        StreakTier.INFERNO -> 3
    }
    for (i in 0 until count) {
        val localPhase = (emberPhase + i * (1f / count)) % 1f
        val alpha = sin(localPhase * PI).toFloat().coerceIn(0f, 1f) * 0.85f
        val xAnchor = when (i) {
            0 -> 0.26f
            1 -> 0.74f
            else -> 0.50f
        }
        val driftX = sin((localPhase * 2f * PI + i).toFloat()) * (w * 0.04f)
        val emberX = w * xAnchor + driftX
        val emberY = h * (0.46f - localPhase * 0.36f)
        val radius = size.minDimension * (0.055f * (1f - localPhase * 0.35f))
        val color = if (i % 2 == 0) StreakFlameCore else flameColor
        drawCircle(
            color = color.copy(alpha = alpha),
            radius = radius,
            center = Offset(emberX, emberY),
        )
    }
}
