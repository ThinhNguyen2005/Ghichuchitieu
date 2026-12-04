package com.notepay.feature.stats.main

import com.google.common.truth.Truth.assertThat
import com.notepay.R
import com.notepay.domain.analytics.StatsRange
import com.notepay.domain.analytics.customPeriod
import com.notepay.domain.analytics.periodFor
import com.notepay.domain.model.Category
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.money.Money
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.LocalDateTime
import org.junit.Test

class StatsChartMetricsBuilderTest {

    private val zone = TimeZone.of("Asia/Ho_Chi_Minh")
    private val today = LocalDate(2026, 12, 3)

    @Test
    fun `rangeLabel formats month year week custom and all periods`() {
        val monthLabel = StatsChartMetricsBuilder.rangeLabel(
            period = periodFor(LocalDate(2026, 12, 1), StatsRange.MONTH),
            today = today,
            zone = zone,
        ) as StatsUiText.Resource
        assertThat(monthLabel.resId).isEqualTo(R.string.stats_date_month_format)
        assertThat(monthLabel.args).containsExactly(12, 2026).inOrder()

        val yearLabel = StatsChartMetricsBuilder.rangeLabel(
            period = periodFor(today, StatsRange.YEAR),
            today = today,
            zone = zone,
        ) as StatsUiText.Resource
        assertThat(yearLabel.resId).isEqualTo(R.string.stats_date_year_format)
        assertThat(yearLabel.args).containsExactly(2026).inOrder()

        // 2026-12-03 (Thu) falls in ISO week 30/11..06/12
        val weekLabel = StatsChartMetricsBuilder.rangeLabel(
            period = periodFor(today, StatsRange.WEEK),
            today = today,
            zone = zone,
        ) as StatsUiText.Resource
        assertThat(weekLabel.resId).isEqualTo(R.string.stats_date_week_format)
        assertThat(weekLabel.args).containsExactly(30, 11, 6, 12).inOrder()

        val customLabel = StatsChartMetricsBuilder.rangeLabel(
            period = customPeriod(LocalDate(2026, 12, 1), LocalDate(2026, 12, 10)),
            today = today,
            zone = zone,
        ) as StatsUiText.Resource
        assertThat(customLabel.resId).isEqualTo(R.string.stats_date_range_format)
        assertThat(customLabel.args).containsExactly("01/12/2026", "10/12/2026").inOrder()

        val allLabel = StatsChartMetricsBuilder.rangeLabel(
            period = periodFor(today, StatsRange.ALL),
            today = today,
            zone = zone,
        ) as StatsUiText.Resource
        assertThat(allLabel.resId).isEqualTo(R.string.stats_date_all_time)
        assertThat(allLabel.args).isEmpty()
    }

    @Test
    fun `buildPeriodBarPoints filters by selected category and maps Money accurately`() {
        val period = periodFor(LocalDate(2026, 12, 1), StatsRange.MONTH)
        val foodInstant = LocalDateTime(2026, 12, 2, 12, 0).toInstant(zone)
        val shoppingInstant = LocalDateTime(2026, 12, 2, 14, 0).toInstant(zone)
        val txs = listOf(
            Transaction(
                id = 1L,
                amount = Money.fromMajorUnit(50_000L),
                type = TransactionType.EXPENSE,
                category = Category.FOOD,
                note = "Lunch",
                walletId = 1L,
                occurredAt = foodInstant,
            ),
            Transaction(
                id = 2L,
                amount = Money.fromMajorUnit(120_000L),
                type = TransactionType.EXPENSE,
                category = Category.SHOPPING,
                note = "Shoes",
                walletId = 1L,
                occurredAt = shoppingInstant,
            ),
        )

        val bars = StatsChartMetricsBuilder.buildPeriodBarPoints(
            transactions = txs,
            type = TransactionType.EXPENSE,
            period = period,
            selectedCategory = Category.FOOD,
            today = today,
            zone = zone,
        )

        assertThat(bars).isNotEmpty()
        assertThat(bars.sumOf { it.amount.amountInCents }).isEqualTo(50_000_00L)
    }
}
