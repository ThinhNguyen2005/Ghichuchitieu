package com.notepay.ui.util

import com.google.common.truth.Truth.assertThat
import com.notepay.core.designsystem.formatter.MoneyFormatter
import com.notepay.domain.money.Money
import org.junit.Test
import java.math.BigDecimal
import java.util.Locale

class MoneyFormatterTest {
    @Test
    fun formatCompactVietnamese_preservesCalendarUnits() {
        assertThat(MoneyFormatter.formatCompactVietnamese(Money(65_000L))).isEqualTo("650")
        assertThat(MoneyFormatter.formatCompactVietnamese(Money(650_000L))).isEqualTo("6k")
        assertThat(MoneyFormatter.formatCompactVietnamese(Money(100_000_000L))).isEqualTo("1Tr")
        assertThat(MoneyFormatter.formatCompactVietnamese(Money(125_000_000L))).isEqualTo("1.3Tr")
    }

    @Test
    fun formatCustom_formatsWithDifferentSymbolsAndPositions() {
        val money = Money(1_250_000_00L) // 1.250.000

        // Default VND after with dot
        val vndAfter = MoneyFormatter.formatCustom(money, currencySymbol = "₫", symbolPosition = "after", thousandSeparator = "dot")
        assertThat(vndAfter).isEqualTo("1.250.000 ₫")

        // USD before with comma
        val usdBefore = MoneyFormatter.formatCustom(money, currencySymbol = "$", symbolPosition = "before", thousandSeparator = "comma")
        assertThat(usdBefore).isEqualTo("$1,250,000")

        // EUR after with dot
        val eurAfter = MoneyFormatter.formatCustom(money, currencySymbol = "€", symbolPosition = "after", thousandSeparator = "dot")
        assertThat(eurAfter).isEqualTo("1.250.000 €")
    }

    @Test
    fun format_usesUnadornedDongSymbol() {
        MoneyFormatter.resetToDefault()
        assertThat(MoneyFormatter.format(Money(500_000L))).isEqualTo("5.000 đ")
    }

    @Test
    fun updateConfig_changesActiveFormatAndResetRestoresDefault() {
        try {
            MoneyFormatter.updateConfig(
                currencyCode = "USD",
                symbolPosition = "before",
                thousandSeparator = "comma",
            )
            assertThat(MoneyFormatter.format(Money(1_250_000_00L))).isEqualTo("$1,250,000")
            assertThat(MoneyFormatter.format(Money(-500_000_00L))).isEqualTo("-$500,000")
        } finally {
            MoneyFormatter.resetToDefault()
        }
        assertThat(MoneyFormatter.format(Money(1_250_000_00L))).isEqualTo("1.250.000 đ")
    }

    @Test
    fun updateConfig_withExchangeRate_convertsVndToTargetCurrency() {
        try {
            MoneyFormatter.updateConfig(
                currencyCode = "USD",
                symbolPosition = "before",
                thousandSeparator = "comma",
                ratePerVnd = BigDecimal("0.00004"),
            )
            assertThat(MoneyFormatter.format(Money(1_250_000_00L))).isEqualTo("$50.00")
            assertThat(MoneyFormatter.format(Money(-450_000_00L))).isEqualTo("-$18.00")
            assertThat(MoneyFormatter.format(Money.ZERO)).isEqualTo("$0")

            MoneyFormatter.updateConfig(
                currencyCode = "JPY",
                symbolPosition = "before",
                thousandSeparator = "comma",
                ratePerVnd = BigDecimal("0.0062"),
            )
            assertThat(MoneyFormatter.format(Money(1_000_000_00L))).isEqualTo("¥6,200")
        } finally {
            MoneyFormatter.resetToDefault()
        }
    }

    @Test
    fun formatCompact_respectsLocaleForVnd() {
        MoneyFormatter.resetToDefault()
        assertThat(MoneyFormatter.formatCompact(Money(65_000L), Locale.ENGLISH)).isEqualTo("650")
        assertThat(MoneyFormatter.formatCompact(Money(650_000L), Locale.ENGLISH)).isEqualTo("6.5K")
        assertThat(MoneyFormatter.formatCompact(Money(100_000_000L), Locale.ENGLISH)).isEqualTo("1M")
        assertThat(MoneyFormatter.formatCompact(Money(125_000_000L), Locale.ENGLISH)).isEqualTo("1.3M")
        assertThat(MoneyFormatter.formatCompact(Money(120_000_000_000L), Locale.ENGLISH)).isEqualTo("1.2B")

        val vi = Locale.forLanguageTag("vi")
        assertThat(MoneyFormatter.formatCompact(Money(150_000_000L), vi)).isEqualTo("1.5Tr")
        assertThat(MoneyFormatter.formatCompact(Money(120_000_000_000L), vi)).isEqualTo("1.2Tỷ")
        assertThat(MoneyFormatter.formatCompactVietnamese(Money(125_000_000L), Locale.ENGLISH)).isEqualTo("1.3M")
    }

    @Test
    fun formatCompact_andCompactVietnamese_convertForeignCurrenciesWithSymbol() {
        try {
            MoneyFormatter.updateConfig(
                currencyCode = "USD",
                symbolPosition = "before",
                thousandSeparator = "comma",
                ratePerVnd = BigDecimal("0.00004"),
            )
            assertThat(MoneyFormatter.formatCompact(Money(1_250_000_00L))).isEqualTo("$50")
            assertThat(MoneyFormatter.formatCompact(Money(-450_000_00L))).isEqualTo("-$18")
            assertThat(MoneyFormatter.formatCompact(Money(312_500_00L))).isEqualTo("$12.50")
            assertThat(MoneyFormatter.formatCompact(Money(37_500_000_00L))).isEqualTo("$1.5K")
            assertThat(MoneyFormatter.formatCompactVietnamese(Money(1_250_000_00L))).isEqualTo("$50")
            assertThat(MoneyFormatter.formatCompactVietnamese(Money(25_000_000_00L))).isEqualTo("$1K")

            MoneyFormatter.updateConfig(
                currencyCode = "EUR",
                symbolPosition = "after",
                thousandSeparator = "dot",
                ratePerVnd = BigDecimal("0.00004"),
            )
            assertThat(MoneyFormatter.formatCompact(Money(1_250_000_00L))).isEqualTo("50 €")
            assertThat(MoneyFormatter.formatCompact(Money(37_500_000_00L))).isEqualTo("1.5K €")

            MoneyFormatter.updateConfig(
                currencyCode = "JPY",
                symbolPosition = "before",
                thousandSeparator = "comma",
                ratePerVnd = BigDecimal("0.0062"),
            )
            assertThat(MoneyFormatter.formatCompact(Money(1_000_000_00L))).isEqualTo("¥6.2K")
            assertThat(MoneyFormatter.formatCompact(Money(100_000_00L))).isEqualTo("¥620")
        } finally {
            MoneyFormatter.resetToDefault()
        }
    }
}
