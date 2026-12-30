package com.notepay.core.designsystem.component.button

import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import com.notepay.core.designsystem.theme.SeasonalSnowCapBody
import com.notepay.core.designsystem.theme.SeasonalSnowCapHighlight
import com.notepay.core.designsystem.theme.SeasonalSnowCapRim

/**
 * Pluggable seasonal skin decorator applied on top of primary action buttons without
 * modifying screen layouts or button logic (Open/Closed Principle).
 */
sealed interface SeasonalAccent {
    data object None : SeasonalAccent
    data object SnowCap : SeasonalAccent
}

val LocalSeasonalAccent = staticCompositionLocalOf<SeasonalAccent> { SeasonalAccent.None }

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

                buildLeftSnowCap(
                    path = leftPath,
                    startX = cornerInset,
                    endX = shoulderLeftEnd,
                    topY = -overhangPx,
                    dropY = dropPx,
                )
                buildRightSnowCap(
                    path = rightPath,
                    startX = shoulderRightStart,
                    endX = w - cornerInset,
                    topY = -overhangPx,
                    dropY = dropPx,
                )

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
