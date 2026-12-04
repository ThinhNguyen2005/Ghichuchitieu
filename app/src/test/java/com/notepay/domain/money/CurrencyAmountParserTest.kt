package com.notepay.domain.money

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class CurrencyAmountParserTest {

    @Test
    fun `sanitizeInput enforces zero-decimal rules for VND and JPY`() {
        assertThat(CurrencyAmountParser.sanitizeInput("100.50abc", "VND")).isEqualTo("10050")
        assertThat(CurrencyAmountParser.sanitizeInput("123456789012345", "VND")).isEqualTo("123456789012")
        assertThat(CurrencyAmountParser.sanitizeInput("-500.2", "JPY", allowNegative = true)).isEqualTo("-5002")
    }

    @Test
    fun `sanitizeInput normalizes decimals and limits precision to 2 digits for USD`() {
        assertThat(CurrencyAmountParser.sanitizeInput("100,50", "USD")).isEqualTo("100.50")
        assertThat(CurrencyAmountParser.sanitizeInput("100.567", "USD")).isEqualTo("100.56")
        assertThat(CurrencyAmountParser.sanitizeInput("10.5.3", "EUR")).isEqualTo("10.53")
        assertThat(CurrencyAmountParser.sanitizeInput(".75", "USD")).isEqualTo("0.75")
    }

    @Test
    fun `parseToMoney parses integer and decimal amounts without float drift`() {
        assertThat(CurrencyAmountParser.parseToMoney("100.50", "USD")).isEqualTo(Money(10_050L))
        assertThat(CurrencyAmountParser.parseToMoney("100,5", "USD")).isEqualTo(Money(10_050L))
        assertThat(CurrencyAmountParser.parseToMoney("19.99", "USD")).isEqualTo(Money(1_999L))
        assertThat(CurrencyAmountParser.parseToMoney("0.01", "USD")).isEqualTo(Money(1L))
        assertThat(CurrencyAmountParser.parseToMoney("50000", "VND")).isEqualTo(Money(5_000_000L))

        assertThat(CurrencyAmountParser.parseToMoney("0", "VND", allowZero = true)).isEqualTo(Money.ZERO)
        assertThat(CurrencyAmountParser.parseToMoney("0.00", "USD", allowZero = true)).isEqualTo(Money.ZERO)
        assertThat(CurrencyAmountParser.parseToMoney("0", "VND", allowZero = false)).isNull()

        assertThat(CurrencyAmountParser.parseToMoney("-12.50", "USD", allowNegative = true)).isEqualTo(Money(-1_250L))
        assertThat(CurrencyAmountParser.parseToMoney("-12.50", "USD", allowNegative = false)).isNull()
        assertThat(CurrencyAmountParser.parseToMoney("12.50", "JPY")).isNull()
        assertThat(CurrencyAmountParser.parseToMoney("999999999999999999.99", "USD")).isNull()
    }

    @Test
    fun `formatForInput formats integer and fractional cents accurately`() {
        assertThat(CurrencyAmountParser.formatForInput(10_050L, "USD")).isEqualTo("100.50")
        assertThat(CurrencyAmountParser.formatForInput(10_005L, "USD")).isEqualTo("100.05")
        assertThat(CurrencyAmountParser.formatForInput(10_000L, "USD")).isEqualTo("100")
        assertThat(CurrencyAmountParser.formatForInput(-25_050L, "EUR")).isEqualTo("-250.50")
        assertThat(CurrencyAmountParser.formatForInput(5_000_000L, "VND")).isEqualTo("50000")
    }
}
