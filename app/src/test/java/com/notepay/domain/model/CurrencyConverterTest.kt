package com.notepay.domain.model

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.test.assertFailsWith

class CurrencyConverterTest {

    private val sampleRates = mapOf(
        "VND" to BigDecimal.ONE,
        "USD" to BigDecimal("0.00004"), // 1 USD = 25,000 VND
        "EUR" to BigDecimal("0.000036"),
        "GBP" to BigDecimal("0.00003"),
        "JPY" to BigDecimal("0.006"), // 1 JPY = 166.666... VND
    )

    @Test
    fun `convertBetween converts VND to USD, USD to VND, cross pairs, and preserves identity`() {
        val vndToUsd = CurrencyConverter.convertBetween(
            amount = BigDecimal("1000000"),
            fromCode = "VND",
            toCode = "USD",
            rates = sampleRates,
        ).setScale(2, RoundingMode.HALF_UP)
        assertThat(vndToUsd).isEqualTo(BigDecimal("40.00"))

        val usdToVnd = CurrencyConverter.convertBetween(
            amount = BigDecimal("2"),
            fromCode = "USD",
            toCode = "VND",
            rates = sampleRates,
        ).setScale(0, RoundingMode.HALF_UP)
        assertThat(usdToVnd).isEqualTo(BigDecimal("50000"))

        val gbpToEur = CurrencyConverter.convertBetween(
            amount = BigDecimal("10"),
            fromCode = "GBP",
            toCode = "EUR",
            rates = sampleRates,
        ).setScale(2, RoundingMode.HALF_UP)
        assertThat(gbpToEur).isEqualTo(BigDecimal("12.00"))

        val identity = CurrencyConverter.convertBetween(
            amount = BigDecimal("123.45"),
            fromCode = "USD",
            toCode = "usd",
            rates = sampleRates,
        )
        assertThat(identity).isEqualTo(BigDecimal("123.45"))
    }

    @Test
    fun `parseFlexibleAmount handles grouping dots, decimal dots, commas, and invalid inputs`() {
        assertThat(CurrencyConverter.parseFlexibleAmount("1.000.000", allowDotAsThousands = true))
            .isEqualTo(BigDecimal("1000000"))
        assertThat(CurrencyConverter.parseFlexibleAmount("500.000", allowDotAsThousands = true))
            .isEqualTo(BigDecimal("500000"))
        assertThat(CurrencyConverter.parseFlexibleAmount("12.50", allowDotAsThousands = false))
            .isEqualTo(BigDecimal("12.50"))
        assertThat(CurrencyConverter.parseFlexibleAmount("12,50", allowDotAsThousands = false))
            .isEqualTo(BigDecimal("12.50"))
        assertThat(CurrencyConverter.parseFlexibleAmount("   ", allowDotAsThousands = true))
            .isNull()
        assertThat(CurrencyConverter.parseFlexibleAmount("abc", allowDotAsThousands = false))
            .isNull()
    }

    @Test
    fun `ratePerVnd and vndPerUnit use live rates and fallback when map is absent`() {
        assertThat(CurrencyConverter.ratePerVnd("USD", sampleRates)).isEqualTo(BigDecimal("0.00004"))
        assertThat(CurrencyConverter.vndPerUnit("USD", sampleRates).setScale(0, RoundingMode.HALF_UP))
            .isEqualTo(BigDecimal("25000"))

        val fallbackVndPerGbp = CurrencyConverter.vndPerUnit("GBP", rates = null)
            .setScale(0, RoundingMode.HALF_UP)
        assertThat(fallbackVndPerGbp).isEqualTo(BigDecimal("32500"))
    }

    @Test
    fun `convertToVndCents uses BigDecimal precision and throws ArithmeticException on overflow`() {
        // $19.99 @ 25,000 VND = 499,750 VND = 49,975,000 cents
        assertThat(CurrencyConverter.convertToVndCents(1_999L, "USD", sampleRates))
            .isEqualTo(49_975_000L)
        // Negative balance preserves sign with exact BigDecimal math
        assertThat(CurrencyConverter.convertToVndCents(-10_000L, "USD", sampleRates))
            .isEqualTo(-250_000_000L)
        // Zero and VND pass through
        assertThat(CurrencyConverter.convertToVndCents(0L, "USD", sampleRates)).isEqualTo(0L)
        assertThat(CurrencyConverter.convertToVndCents(123_456L, "VND", sampleRates)).isEqualTo(123_456L)

        assertFailsWith<ArithmeticException> {
            CurrencyConverter.convertToVndCents(Long.MAX_VALUE, "USD", sampleRates)
        }
    }

    @Test
    fun `formatForeignAmount respects zero-decimal currencies JPY and KRW`() {
        assertThat(CurrencyConverter.formatForeignAmount(150_000L, "JPY")).isEqualTo("¥1,500")
        assertThat(CurrencyConverter.formatForeignAmount(12_350L, "JPY")).isEqualTo("¥124")
        assertThat(CurrencyConverter.formatForeignAmount(500_000L, "KRW")).isEqualTo("₩5,000")
        assertThat(CurrencyConverter.formatForeignAmount(12_350L, "KRW")).isEqualTo("₩124")
        assertThat(CurrencyConverter.formatForeignAmount(20_500L, "USD")).isEqualTo("$205")
        assertThat(CurrencyConverter.formatForeignAmount(20_550L, "USD")).isEqualTo("$205.50")
    }

    @Test
    fun `convertCentsBetweenOrNull converts cross pairs strictly and rejects missing or invalid rates`() {
        // Same currency returns identity
        assertThat(CurrencyConverter.convertCentsBetweenOrNull(1_250L, "USD", "usd", null))
            .isEqualTo(1_250L)
        // Non-positive rejected
        assertThat(CurrencyConverter.convertCentsBetweenOrNull(0L, "USD", "VND", sampleRates)).isNull()
        assertThat(CurrencyConverter.convertCentsBetweenOrNull(-100L, "USD", "VND", sampleRates)).isNull()
        // USD -> VND: $10.00 = 250,000 VND
        assertThat(CurrencyConverter.convertCentsBetweenOrNull(1_000L, "USD", "VND", sampleRates))
            .isEqualTo(25_000_000L)
        // VND -> USD: 1,000,000 VND = $40.00
        assertThat(CurrencyConverter.convertCentsBetweenOrNull(100_000_000L, "VND", "USD", sampleRates))
            .isEqualTo(4_000L)
        // USD -> JPY (zero-decimal): $10.00 -> 250,000 VND -> ¥1,500
        assertThat(CurrencyConverter.convertCentsBetweenOrNull(1_000L, "USD", "JPY", sampleRates))
            .isEqualTo(150_000L)
        // Missing / zero / negative rates return null (no fallback)
        assertThat(CurrencyConverter.convertCentsBetweenOrNull(1_000L, "USD", "VND", null)).isNull()
        assertThat(
            CurrencyConverter.convertCentsBetweenOrNull(1_000L, "USD", "VND", mapOf("USD" to BigDecimal.ZERO)),
        ).isNull()
        assertThat(
            CurrencyConverter.convertCentsBetweenOrNull(1_000L, "USD", "SGD", sampleRates),
        ).isNull()
        // Tiny amount that rounds to 0 cents returns null
        assertThat(CurrencyConverter.convertCentsBetweenOrNull(100L, "VND", "USD", sampleRates)).isNull()
        // Overflow returns null
        assertThat(CurrencyConverter.convertCentsBetweenOrNull(Long.MAX_VALUE, "USD", "VND", sampleRates)).isNull()
    }
}
