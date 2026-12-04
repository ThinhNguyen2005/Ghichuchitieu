package com.notepay.domain.money

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class CurrencyParserEngineTest {

    @Test
    fun `parseInputText parses standard numbers`() {
        val result = CurrencyParserEngine.parseInputText("50000")
        assertThat(result).isInstanceOf(MoneyParseResult.Success::class.java)
        val success = result as MoneyParseResult.Success
        assertThat(success.money.amountInCents).isEqualTo(5_000_000L)
        assertThat(success.sanitizedInput).isEqualTo("50000")
    }

    @Test
    fun `parseInputText parses shorthand k M B tr with and without currency suffix`() {
        val kRes = CurrencyParserEngine.parseInputText("50k") as MoneyParseResult.Success
        assertThat(kRes.money.amountInCents).isEqualTo(5_000_000L)

        val kDong = CurrencyParserEngine.parseInputText("50k đ") as MoneyParseResult.Success
        assertThat(kDong.money.amountInCents).isEqualTo(5_000_000L)
        assertThat(kDong.sanitizedInput).isEqualTo("50000")

        val mRes = CurrencyParserEngine.parseInputText("1.5M") as MoneyParseResult.Success
        assertThat(mRes.money.amountInCents).isEqualTo(150_000_000L)

        val mVnd = CurrencyParserEngine.parseInputText("1.5M VND") as MoneyParseResult.Success
        assertThat(mVnd.money.amountInCents).isEqualTo(150_000_000L)
        assertThat(mVnd.sanitizedInput).isEqualTo("1500000")

        val trRes = CurrencyParserEngine.parseInputText("2tr") as MoneyParseResult.Success
        assertThat(trRes.money.amountInCents).isEqualTo(200_000_000L)

        val compoundVn = CurrencyParserEngine.parseInputText("80k5") as MoneyParseResult.Success
        assertThat(compoundVn.money.amountInCents).isEqualTo(8_050_000L)
    }

    @Test
    fun `parseInputText handles thousands separators and currency symbols`() {
        val res = CurrencyParserEngine.parseInputText("100.000 đ") as MoneyParseResult.Success
        assertThat(res.money.amountInCents).isEqualTo(10_000_000L)

        val resVnd = CurrencyParserEngine.parseInputText("50,000 VND") as MoneyParseResult.Success
        assertThat(resVnd.money.amountInCents).isEqualTo(5_000_000L)
    }

    @Test
    fun `parseInputText preserves 2-decimal foreign currency amounts and applies HALF_UP rounding`() {
        val dollar = CurrencyParserEngine.parseInputText("$12.50") as MoneyParseResult.Success
        assertThat(dollar.money).isEqualTo(Money(1_250L))
        assertThat(dollar.sanitizedInput).isEqualTo("12.50")

        val usd = CurrencyParserEngine.parseInputText("12.50 USD") as MoneyParseResult.Success
        assertThat(usd.money).isEqualTo(Money(1_250L))
        assertThat(usd.sanitizedInput).isEqualTo("12.50")

        val sgd = CurrencyParserEngine.parseInputText("S$0.50") as MoneyParseResult.Success
        assertThat(sgd.money).isEqualTo(Money(50L))
        assertThat(sgd.sanitizedInput).isEqualTo("0.50")

        val halfUp = CurrencyParserEngine.parseInputText("12.505 USD") as MoneyParseResult.Success
        assertThat(halfUp.money).isEqualTo(Money(1_251L))
        assertThat(halfUp.sanitizedInput).isEqualTo("12.51")

        val halfDown = CurrencyParserEngine.parseInputText("12.504 USD") as MoneyParseResult.Success
        assertThat(halfDown.money).isEqualTo(Money(1_250L))
        assertThat(halfDown.sanitizedInput).isEqualTo("12.50")
    }

    @Test
    fun `parseInputText handles negative numbers`() {
        val res = CurrencyParserEngine.parseInputText("-50k") as MoneyParseResult.Success
        assertThat(res.money.amountInCents).isEqualTo(-5_000_000L)

        val negUsd = CurrencyParserEngine.parseInputText("-$12.50") as MoneyParseResult.Success
        assertThat(negUsd.money).isEqualTo(Money(-1_250L))
    }

    @Test
    fun `parseInputText returns invalid for empty, blank, or overflowing input`() {
        assertThat(CurrencyParserEngine.parseInputText("  "))
            .isInstanceOf(MoneyParseResult.InvalidInput::class.java)
        assertThat(CurrencyParserEngine.parseInputText("99999999999999999999"))
            .isInstanceOf(MoneyParseResult.InvalidInput::class.java)
        assertThat(CurrencyParserEngine.parseInputText("-99999999999999999999"))
            .isInstanceOf(MoneyParseResult.InvalidInput::class.java)
        assertThat(CurrencyParserEngine.parseInputText("92233720368547759"))
            .isInstanceOf(MoneyParseResult.InvalidInput::class.java)
    }
}
