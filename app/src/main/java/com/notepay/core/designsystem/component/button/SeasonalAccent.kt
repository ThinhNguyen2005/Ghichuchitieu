package com.notepay.core.designsystem.component.button

import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import com.notepay.core.designsystem.theme.SeasonalBlossomCenter
import com.notepay.core.designsystem.theme.SeasonalBlossomPetal
import com.notepay.core.designsystem.theme.SeasonalLanternGlow
import com.notepay.core.designsystem.theme.SeasonalLanternGold
import com.notepay.core.designsystem.theme.SeasonalSnowCapBody
import com.notepay.core.designsystem.theme.SeasonalSnowCapHighlight
import com.notepay.core.designsystem.theme.SeasonalSnowCapRim
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Pluggable seasonal skin decorator applied on top of primary action buttons without
 * modifying screen layouts or button logic (Open/Closed Principle).
 */
sealed interface SeasonalAccent {
    data object None : SeasonalAccent
    data object SnowCap : SeasonalAccent
    data object Blossom : SeasonalAccent
    data object Lantern : SeasonalAccent
}

val LocalSeasonalAccent = staticCompositionLocalOf<SeasonalAccent> { SeasonalAccent.None }

/** Renders the active [SeasonalAccent] overlay anchored to the top shoulders of a pill button. */
@Composable
fun SeasonalAccentOverlay(
    accent: SeasonalAccent,
    modifier: Modifier = Modifier,
) {
    when (accent) {
        SeasonalAccent.None -> Unit
        SeasonalAccent.SnowCap -> SnowCapOverlay(modifier = modifier)
        SeasonalAccent.Blossom -> BlossomCornerOverlay(modifier = modifier)
        SeasonalAccent.Lantern -> LanternCornerOverlay(modifier = modifier)
    }
}

/**
 * Draws organic snow caps strictly over the top-left and top-right rounded shoulders of a
 * pill button, keeping the center completely clear for label legibility.
 * Allocates [Path] and [Brush] outside the draw lambda via [remember] and [drawWithCache].
 */
@Composable
fun SnowCapOverlay(modifier: Modifier = Modifier) {
    val leftPath = remember { Path() }
    val rightPath = remember { Path() }

    Spacer(
        modifier = modifier
            .graphicsLayer { clip = false }
            .drawWithCache {
                val w = size.width
                val h = size.height
                val overhangPx = 3.dp.toPx()
                val dropPx = 11.dp.toPx().coerceAtMost(h * 0.28f)
                val shoulderLeftEnd = w * 0.30f
                val shoulderRightStart = w * 0.70f
                val cornerInset = 4.dp.toPx()

                buildLeftSnowCap(leftPath, cornerInset, shoulderLeftEnd, -overhangPx, dropPx)
                buildRightSnowCap(rightPath, shoulderRightStart, w - cornerInset, -overhangPx, dropPx)

                val snowBrush = Brush.verticalGradient(
                    colors = listOf(SeasonalSnowCapHighlight, SeasonalSnowCapBody),
                    startY = -overhangPx,
                    endY = dropPx,
                )
                val rimStroke = Stroke(width = 1.dp.toPx())

                onDrawBehind {
                    drawPath(path = leftPath, brush = snowBrush)
                    drawPath(path = leftPath, color = SeasonalSnowCapRim, style = rimStroke)
                    drawPath(path = rightPath, brush = snowBrush)
                    drawPath(path = rightPath, color = SeasonalSnowCapRim, style = rimStroke)
                }
            },
    )
}

/** Subtle apricot/peach blossom clusters anchored to the top corners for Tết. */
@Composable
private fun BlossomCornerOverlay(modifier: Modifier = Modifier) {
    Spacer(
        modifier = modifier
            .graphicsLayer { clip = false }
            .drawWithCache {
                val r = 4.2.dp.toPx()
                val leftCenters = listOf(
                    Offset(14.dp.toPx(), 1.dp.toPx()),
                    Offset(24.dp.toPx(), 5.dp.toPx()),
                )
                val rightCenters = listOf(
                    Offset(size.width - 14.dp.toPx(), 1.dp.toPx()),
                    Offset(size.width - 24.dp.toPx(), 5.dp.toPx()),
                )
                onDrawBehind {
                    (leftCenters + rightCenters).forEach { center ->
                        drawFivePetalFlower(
                            center = center,
                            petalRadius = r,
                            petalColor = SeasonalBlossomPetal,
                            coreColor = SeasonalBlossomCenter,
                        )
                    }
                }
            },
    )
}

/** Subtle golden lantern glow accents anchored to the top corners for Mid-Autumn. */
@Composable
private fun LanternCornerOverlay(modifier: Modifier = Modifier) {
    Spacer(
        modifier = modifier
            .graphicsLayer { clip = false }
            .drawWithCache {
                val glowRadius = 11.dp.toPx()
                val dotRadius = 3.2.dp.toPx()
                val anchors = listOf(
                    Offset(18.dp.toPx(), 2.dp.toPx()),
                    Offset(size.width - 18.dp.toPx(), 2.dp.toPx()),
                )
                val brushes = anchors.map { center ->
                    center to Brush.radialGradient(
                        colors = listOf(SeasonalLanternGlow, Color.Transparent),
                        center = center,
                        radius = glowRadius,
                    )
                }
                onDrawBehind {
                    brushes.forEach { (center, brush) ->
                        drawCircle(brush = brush, radius = glowRadius, center = center)
                        drawCircle(color = SeasonalLanternGold, radius = dotRadius, center = center)
                    }
                }
            },
    )
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawFivePetalFlower(
    center: Offset,
    petalRadius: Float,
    petalColor: Color,
    coreColor: Color,
) {
    val orbit = petalRadius * 0.65f
    repeat(5) { idx ->
        val angle = idx * (2.0 * PI / 5.0)
        val px = center.x + (cos(angle) * orbit).toFloat()
        val py = center.y + (sin(angle) * orbit).toFloat()
        drawCircle(color = petalColor, radius = petalRadius * 0.55f, center = Offset(px, py))
    }
    drawCircle(color = coreColor, radius = petalRadius * 0.36f, center = center)
}

private fun buildLeftSnowCap(
    path: Path,
    startX: Float,
    endX: Float,
    topY: Float,
    dropY: Float,
) {
    val span = (endX - startX).coerceAtLeast(1f)
    path.reset()
    path.moveTo(startX, dropY * 0.85f)
    path.cubicTo(
        startX + span * 0.04f, topY - dropY * 0.05f,
        startX + span * 0.24f, topY - dropY * 0.25f,
        startX + span * 0.44f, topY + dropY * 0.12f,
    )
    path.cubicTo(
        startX + span * 0.62f, topY - dropY * 0.18f,
        startX + span * 0.88f, topY - dropY * 0.05f,
        endX, topY + dropY * 0.42f,
    )
    path.cubicTo(
        startX + span * 0.90f, dropY * 0.92f,
        startX + span * 0.72f, dropY * 0.56f,
        startX + span * 0.58f, dropY * 0.88f,
    )
    path.cubicTo(
        startX + span * 0.42f, dropY * 1.12f,
        startX + span * 0.26f, dropY * 0.52f,
        startX + span * 0.14f, dropY * 0.96f,
    )
    path.cubicTo(
        startX + span * 0.06f, dropY * 1.10f,
        startX + span * 0.01f, dropY * 0.98f,
        startX, dropY * 0.85f,
    )
    path.close()
}

private fun buildRightSnowCap(
    path: Path,
    startX: Float,
    endX: Float,
    topY: Float,
    dropY: Float,
) {
    val span = (endX - startX).coerceAtLeast(1f)
    path.reset()
    path.moveTo(startX, topY + dropY * 0.42f)
    path.cubicTo(
        startX + span * 0.14f, topY - dropY * 0.08f,
        startX + span * 0.38f, topY - dropY * 0.18f,
        startX + span * 0.56f, topY + dropY * 0.10f,
    )
    path.cubicTo(
        startX + span * 0.76f, topY - dropY * 0.26f,
        startX + span * 0.96f, topY - dropY * 0.04f,
        endX, dropY * 0.85f,
    )
    path.cubicTo(
        startX + span * 0.98f, dropY * 1.00f,
        startX + span * 0.92f, dropY * 1.12f,
        startX + span * 0.84f, dropY * 0.92f,
    )
    path.cubicTo(
        startX + span * 0.72f, dropY * 0.55f,
        startX + span * 0.56f, dropY * 1.10f,
        startX + span * 0.40f, dropY * 0.84f,
    )
    path.cubicTo(
        startX + span * 0.26f, dropY * 0.58f,
        startX + span * 0.10f, dropY * 0.94f,
        startX, topY + dropY * 0.42f,
    )
    path.close()
}
