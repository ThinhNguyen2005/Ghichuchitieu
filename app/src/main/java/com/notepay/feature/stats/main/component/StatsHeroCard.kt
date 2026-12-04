package com.notepay.feature.stats.main.component

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.TrendingDown
import androidx.compose.material.icons.automirrored.rounded.TrendingUp
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.notepay.R
import com.notepay.core.designsystem.component.effect.iosCardShadow
import com.notepay.core.designsystem.formatter.MoneyFormatter
import com.notepay.core.designsystem.theme.AppTheme
import com.notepay.core.designsystem.theme.HomeHeroCardDarkBottom
import com.notepay.core.designsystem.theme.HomeHeroCardDarkRim
import com.notepay.core.designsystem.theme.HomeHeroCardDarkTop
import com.notepay.core.designsystem.theme.HomeHeroCardLightBottom
import com.notepay.core.designsystem.theme.HomeHeroCardLightRim
import com.notepay.core.designsystem.theme.HomeHeroCardLightTop
import com.notepay.core.navigation.NotePayAnimatedContent
import com.notepay.domain.money.Money
import com.notepay.feature.stats.main.StatsUiState
import com.notepay.feature.stats.main.tabularNums
import kotlin.math.abs

/** Luminous iOS elevated hero summary card for Reports. */
@Composable
internal fun StatsInkHeroCard(
    state: StatsUiState,
    metric: StatsMetric,
    showAmounts: Boolean,
    onMetricChanged: (StatsMetric) -> Unit,
) {
    val colors = AppTheme.colors
    val isLight = colors.isLight
    val isExpense = metric == StatsMetric.CHI_TIEU
    val total = if (isExpense) state.totalExpense else state.totalIncome
    val counterpartTotal = if (isExpense) state.totalIncome else state.totalExpense
    val previousTotal = if (isExpense) state.previousExpense else state.previousIncome
    val difference = if (previousTotal != null) total.amountInCents - previousTotal.amountInCents else null
    val cardShape = AppTheme.shapes.corner28
    val isLargeFont = LocalDensity.current.fontScale >= 1.45f

    val heroGradient = remember(isLight) {
        val top = if (isLight) HomeHeroCardLightTop else HomeHeroCardDarkTop
        val bottom = if (isLight) HomeHeroCardLightBottom else HomeHeroCardDarkBottom
        Brush.verticalGradient(listOf(top, bottom))
    }
    val rimColor = if (isLight) HomeHeroCardLightRim else HomeHeroCardDarkRim

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .iosCardShadow(shape = cardShape, elevated = true),
        shape = cardShape,
        color = Color.Transparent,
        contentColor = colors.textPrimary,
        border = BorderStroke(1.dp, rimColor),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(heroGradient)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HeroMetricPill(
                    label = stringResource(R.string.stats_expense),
                    icon = Icons.AutoMirrored.Rounded.TrendingDown,
                    selected = isExpense,
                    onClick = { onMetricChanged(StatsMetric.CHI_TIEU) },
                    modifier = Modifier.weight(1f),
                )
                HeroMetricPill(
                    label = stringResource(R.string.stats_income),
                    icon = Icons.AutoMirrored.Rounded.TrendingUp,
                    selected = !isExpense,
                    onClick = { onMetricChanged(StatsMetric.THU_NHAP) },
                    modifier = Modifier.weight(1f),
                )
            }

            Column(
                modifier = Modifier.semantics(mergeDescendants = true) {},
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = stringResource(
                        if (isExpense) R.string.stats_total_expense else R.string.stats_total_income,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )

                NotePayAnimatedContent(
                    targetState = total to showAmounts,
                    label = "StatsHeroAmount",
                ) { (targetAmount, visible) ->
                    Text(
                        text = MoneyFormatter.format(targetAmount, visible),
                        style = AppTheme.typography.amountHero,
                        color = colors.textPrimary,
                        maxLines = if (isLargeFont) 2 else 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            HeroCashflowRatioBar(
                incomeCents = state.totalIncome.amountInCents,
                expenseCents = state.totalExpense.amountInCents,
                showAmounts = showAmounts,
            )

            HorizontalDivider(thickness = 0.5.dp, color = colors.hairline)

            HeroCashflowSummaryRow(
                isExpense = isExpense,
                counterpartTotal = counterpartTotal,
                netCents = state.totalIncome.amountInCents - state.totalExpense.amountInCents,
                showAmounts = showAmounts,
                isLargeFont = isLargeFont,
            )

            if (difference != null && difference != 0L && showAmounts) {
                val isDecrease = difference < 0L
                val isGood = if (isExpense) isDecrease else !isDecrease
                val badgeColor = if (isGood) colors.success else colors.error
                val badgeIcon = if (isGood) Icons.Rounded.CheckCircle else Icons.Rounded.Warning
                val absFormatted = MoneyFormatter.format(Money(abs(difference)))
                val bannerText = when {
                    isExpense && isDecrease -> stringResource(R.string.stats_banner_expense_decrease, absFormatted)
                    isExpense -> stringResource(R.string.stats_banner_expense_increase, absFormatted)
                    !isDecrease -> stringResource(R.string.stats_banner_income_increase, absFormatted)
                    else -> stringResource(R.string.stats_banner_income_decrease, absFormatted)
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(AppTheme.shapes.corner16)
                        .background(badgeColor.copy(alpha = if (isLight) 0.10f else 0.16f))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = badgeIcon,
                        contentDescription = null,
                        tint = badgeColor,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = bannerText,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = badgeColor,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun HeroCashflowRatioBar(
    incomeCents: Long,
    expenseCents: Long,
    showAmounts: Boolean,
) {
    if (!showAmounts || (incomeCents <= 0L && expenseCents <= 0L)) return
    val totalFlow = (incomeCents + expenseCents).coerceAtLeast(1L)
    val incomeWeight = (incomeCents.toFloat() / totalFlow.toFloat()).coerceIn(0f, 1f)
    val expenseWeight = (1f - incomeWeight).coerceAtLeast(0f)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(6.dp)
            .clip(AppTheme.shapes.capsule)
            .background(AppTheme.colors.surfaceSunken),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        if (incomeWeight > 0f) {
            Box(
                modifier = Modifier
                    .weight(incomeWeight)
                    .fillMaxHeight()
                    .background(AppTheme.colors.success),
            )
        }
        if (expenseWeight > 0f) {
            Box(
                modifier = Modifier
                    .weight(expenseWeight)
                    .fillMaxHeight()
                    .background(AppTheme.colors.error),
            )
        }
    }
}

@Composable
private fun HeroCashflowSummaryRow(
    isExpense: Boolean,
    counterpartTotal: Money,
    netCents: Long,
    showAmounts: Boolean,
    isLargeFont: Boolean,
) {
    val isLight = AppTheme.colors.isLight
    val tileAlpha = if (isLight) 0.10f else 0.16f
    val counterpartColor = if (isExpense) AppTheme.colors.success else AppTheme.colors.error
    val counterpartIcon = if (isExpense) {
        Icons.AutoMirrored.Rounded.TrendingUp
    } else {
        Icons.AutoMirrored.Rounded.TrendingDown
    }
    val counterpartSign = if (!showAmounts) "" else if (isExpense) "+" else "−"
    val counterpartAmount = "$counterpartSign${MoneyFormatter.format(counterpartTotal, showAmounts)}"
    val counterpartLabel = stringResource(if (isExpense) R.string.stats_income else R.string.stats_expense)

    val netColor = if (netCents >= 0L) AppTheme.colors.success else AppTheme.colors.error
    val formattedNetAbs = MoneyFormatter.format(Money(abs(netCents)), showAmounts)
    val netValueText = when {
        !showAmounts -> formattedNetAbs
        netCents >= 0L -> stringResource(R.string.amount_positive_format, formattedNetAbs)
        else -> stringResource(R.string.amount_negative_format, formattedNetAbs)
    }
    val netLabel = stringResource(R.string.stats_net_balance_label)

    if (isLargeFont) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            StatsHeroInsetTile(
                label = counterpartLabel,
                amountText = counterpartAmount,
                accentColor = counterpartColor,
                containerAlpha = tileAlpha,
                icon = counterpartIcon,
                modifier = Modifier.fillMaxWidth(),
            )
            StatsHeroInsetTile(
                label = netLabel,
                amountText = netValueText,
                accentColor = netColor,
                containerAlpha = tileAlpha,
                icon = if (netCents >= 0L) {
                    Icons.AutoMirrored.Rounded.TrendingUp
                } else {
                    Icons.AutoMirrored.Rounded.TrendingDown
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    } else {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            StatsHeroInsetTile(
                label = counterpartLabel,
                amountText = counterpartAmount,
                accentColor = counterpartColor,
                containerAlpha = tileAlpha,
                icon = counterpartIcon,
                modifier = Modifier.weight(1f),
            )
            StatsHeroInsetTile(
                label = netLabel,
                amountText = netValueText,
                accentColor = netColor,
                containerAlpha = tileAlpha,
                icon = if (netCents >= 0L) {
                    Icons.AutoMirrored.Rounded.TrendingUp
                } else {
                    Icons.AutoMirrored.Rounded.TrendingDown
                },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun StatsHeroInsetTile(
    label: String,
    amountText: String,
    accentColor: Color,
    containerAlpha: Float,
    icon: ImageVector,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = AppTheme.shapes.corner16,
        color = accentColor.copy(alpha = containerAlpha),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .semantics(mergeDescendants = true) {}
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = accentColor,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    color = AppTheme.colors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = amountText,
                style = MaterialTheme.typography.labelLarge.tabularNums,
                fontWeight = FontWeight.Bold,
                color = accentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun HeroMetricPill(
    label: String,
    icon: ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(AppTheme.shapes.capsule)
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = onClick,
            ),
        shape = AppTheme.shapes.capsule,
        color = if (selected) AppTheme.colors.sand else AppTheme.colors.surfaceSunken,
        contentColor = if (selected) AppTheme.colors.onSand else AppTheme.colors.textSecondary,
        border = if (selected) BorderStroke(0.5.dp, AppTheme.colors.hairline) else null,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
