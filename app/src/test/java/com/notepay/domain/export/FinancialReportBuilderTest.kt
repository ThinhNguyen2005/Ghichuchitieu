package com.notepay.domain.export

import com.google.common.truth.Truth.assertThat
import com.notepay.domain.model.Category
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.model.Wallet
import com.notepay.domain.money.Money
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import org.junit.Test
import java.math.BigDecimal

class FinancialReportBuilderTest {

    private val builder = FinancialReportBuilder()
    private val filter = FinancialReportFilter(
        startDate = LocalDate(2026, 10, 1),
        endDate = LocalDate(2026, 10, 31),
    )

    private fun txAt(
        id: Long,
        cents: Long,
        type: TransactionType,
        walletId: Long,
        day: Int,
        category: Category = Category.FOOD,
    ): Transaction = Transaction(
        id = id,
        amount = Money(cents),
        type = type,
        category = category,
        note = "tx_$id",
        occurredAt = LocalDateTime(LocalDate(2026, 10, day), LocalTime(10, 0)).toInstant(TimeZone.UTC),
        walletId = walletId,
    )

    @Test
    fun `single USD wallet report preserves 2-decimal precision in rows summary and CSV`() {
        val usdWallet = Wallet(
            id = 1L,
            name = "USD Card",
            initialBalance = Money.ZERO,
            iconKey = "card",
            colorKey = "primary",
            currencyCode = "USD",
        )
        val txs = listOf(
            txAt(1L, 12_50L, TransactionType.EXPENSE, walletId = 1L, day = 10),
            txAt(2L, 7_25L, TransactionType.EXPENSE, walletId = 1L, day = 11),
            txAt(3L, 100_50L, TransactionType.INCOME, walletId = 1L, day = 12, category = Category.SALARY),
        )

        val report = builder.build(
            transactions = txs,
            wallets = listOf(usdWallet),
            filter = filter,
            zone = TimeZone.UTC,
        )

        assertThat(report.summaryCurrencyCode).isEqualTo("USD")
        assertThat(report.totalIncomeAmount).isEqualTo(BigDecimal("100.50"))
        assertThat(report.totalExpenseAmount).isEqualTo(BigDecimal("19.75"))
        assertThat(report.netProfitAmount).isEqualTo(BigDecimal("80.75"))
        assertThat(report.rows.map { it.amountDecimal })
            .containsExactly(BigDecimal("100.50"), BigDecimal("7.25"), BigDecimal("12.50"))
            .inOrder()

        val csv = FinancialCsvExporter().buildCsvString(report)
        assertThat(csv).contains(",12.50,USD,")
        assertThat(csv).contains(",7.25,USD,")
        assertThat(csv).contains(",100.50,USD,")
    }

    @Test
    fun `zero-decimal foreign currency JPY uses scale 0 without trailing decimals`() {
        val jpyWallet = Wallet(
            id = 1L,
            name = "JPY Travel",
            initialBalance = Money.ZERO,
            iconKey = "cash",
            colorKey = "primary",
            currencyCode = "JPY",
        )
        val txs = listOf(txAt(1L, 150_000L, TransactionType.EXPENSE, walletId = 1L, day = 5))

        val report = builder.build(
            transactions = txs,
            wallets = listOf(jpyWallet),
            filter = filter,
            zone = TimeZone.UTC,
        )

        assertThat(report.summaryCurrencyCode).isEqualTo("JPY")
        assertThat(report.totalExpenseAmount).isEqualTo(BigDecimal("1500"))
        assertThat(report.rows.single().amountDecimal).isEqualTo(BigDecimal("1500"))
    }

    @Test
    fun `mixed-currency report converts summary and category totals to VND while preserving row currency`() {
        val vndWallet = Wallet(
            id = 1L,
            name = "VND Cash",
            initialBalance = Money.ZERO,
            iconKey = "cash",
            colorKey = "primary",
            currencyCode = "VND",
        )
        val usdWallet = Wallet(
            id = 2L,
            name = "USD Bank",
            initialBalance = Money.ZERO,
            iconKey = "bank",
            colorKey = "primary",
            currencyCode = "USD",
        )
        val rates = mapOf("VND" to BigDecimal.ONE, "USD" to BigDecimal("0.00004")) // 1 USD = 25,000 VND
        val txs = listOf(
            txAt(1L, 500_000_00L, TransactionType.EXPENSE, walletId = 1L, day = 5), // 500,000 VND
            txAt(2L, 10_50L, TransactionType.EXPENSE, walletId = 2L, day = 6), // $10.50 = 262,500 VND
            txAt(3L, 100_00L, TransactionType.INCOME, walletId = 2L, day = 7, category = Category.SALARY), // $100 = 2,500,000 VND
        )

        val report = builder.build(
            transactions = txs,
            wallets = listOf(vndWallet, usdWallet),
            filter = filter,
            zone = TimeZone.UTC,
            walletCurrencyById = mapOf(1L to "VND", 2L to "USD"),
            vndRates = rates,
        )

        assertThat(report.summaryCurrencyCode).isEqualTo("VND")
        assertThat(report.totalIncomeAmount).isEqualTo(BigDecimal("2500000"))
        assertThat(report.totalExpenseAmount).isEqualTo(BigDecimal("762500"))
        assertThat(report.netProfitAmount).isEqualTo(BigDecimal("1737500"))

        val usdRow = report.rows.first { it.currencyCode == "USD" && it.type == TransactionType.EXPENSE }
        assertThat(usdRow.amountDecimal).isEqualTo(BigDecimal("10.50"))
        val usdBreakdown = report.walletBreakdowns.first { it.walletId == 2L }
        assertThat(usdBreakdown.totalExpenseAmount).isEqualTo(BigDecimal("10.50"))
        assertThat(usdBreakdown.totalIncomeAmount).isEqualTo(BigDecimal("100.00"))
    }
}
