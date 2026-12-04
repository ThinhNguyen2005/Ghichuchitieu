package com.notepay.feature.stats.main

import com.notepay.R
import com.notepay.core.designsystem.formatter.PresentationDateFormatter
import com.notepay.domain.analytics.PeriodBarData
import com.notepay.domain.analytics.StatsChartCalculator
import com.notepay.domain.analytics.StatsPeriod
import com.notepay.domain.analytics.StatsRange
import com.notepay.domain.model.Category
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.money.Money
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import kotlinx.datetime.number
import kotlinx.datetime.toInstant

/**
 * Pure date-label and chart-bar transformation helpers extracted from [StatsViewModel].
 */
internal object StatsChartMetricsBuilder {

    fun rangeLabel(
        period: StatsPeriod,
        today: LocalDate,
        zone: TimeZone,
    ): StatsUiText {
        val anchor = period.start ?: today
        val endInclusive = period.endExclusive?.minus(DatePeriod(days = 1)) ?: today
        return when (period.range) {
            StatsRange.MONTH -> StatsUiText.Resource(
                R.string.stats_date_month_format,
                listOf(anchor.month.number, anchor.year),
            )
            StatsRange.WEEK -> StatsUiText.Resource(
                R.string.stats_date_week_format,
                listOf(anchor.day, anchor.month.number, endInclusive.day, endInclusive.month.number),
            )
            StatsRange.YEAR -> StatsUiText.Resource(
                R.string.stats_date_year_format,
                listOf(anchor.year),
            )
            StatsRange.ALL -> StatsUiText.Resource(R.string.stats_date_all_time)
            StatsRange.CUSTOM -> StatsUiText.Resource(
                R.string.stats_date_range_format,
                listOf(formatDate(anchor, zone), formatDate(endInclusive, zone)),
            )
        }
    }

    fun formatDate(date: LocalDate, zone: TimeZone): String {
        val instant = LocalDateTime(date.year, date.month.number, date.day, 0, 0).toInstant(zone)
        return PresentationDateFormatter.formatDate(instant, zone)
    }

    fun buildPeriodBarPoints(
        transactions: List<Transaction>,
        type: TransactionType,
        period: StatsPeriod?,
        selectedCategory: Category?,
        today: LocalDate,
        zone: TimeZone,
    ): List<PeriodBarPoint> = StatsChartCalculator.buildPeriodBars(
        transactions = transactions,
        type = type,
        period = period,
        selectedCategory = selectedCategory,
        today = today,
        zone = zone,
    ).map { it.toUiPoint() }

    private fun PeriodBarData.toUiPoint(): PeriodBarPoint = PeriodBarPoint(
        key = key,
        bucketKind = bucketKind,
        indexValue = indexValue,
        monthValue = monthValue,
        amount = Money(amountInCents),
        isCurrentBucket = isCurrentBucket,
    )
}
