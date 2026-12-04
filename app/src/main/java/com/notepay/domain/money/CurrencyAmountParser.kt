package com.notepay.domain.money

import com.notepay.domain.model.CurrencyConverter
import java.math.BigDecimal
import java.util.Locale
import kotlin.math.abs

/**
 * Single source of truth for sanitizing, parsing, and editing-string formatting of
 * currency amounts across zero-decimal (`VND`, `JPY`, `KRW`) and 2-decimal currencies.
 *
 * All parsing avoids IEEE-754 floating-point math by converting decimal strings directly
 * via [BigDecimal.movePointRight].
 */
object CurrencyAmountParser {

    const val MAX_INTEGER_DIGITS = 12
    private val DECIMAL_AMOUNT_REGEX = Regex("""^\d+(?:\.\d{1,2})?$""")
    private val MAX_CENTS_DECIMAL = BigDecimal.valueOf(Long.MAX_VALUE)

    fun isZeroDecimal(currencyCode: String): Boolean =
        currencyCode.uppercase(Locale.ROOT) in CurrencyConverter.zeroDecimalCurrencies

    /**
     * Filters live keystrokes in an amount field:
     * - Zero-decimal currencies (`VND`, `JPY`, `KRW`): digits only (plus optional leading `-`
     *   when [allowNegative] is true), capped at [MAX_INTEGER_DIGITS].
     * - 2-decimal currencies: digits plus at most one decimal separator (`,` normalized to `.`)
     *   and up to 2 fractional digits.
     */
    fun sanitizeInput(
        raw: String,
        currencyCode: String,
        allowNegative: Boolean = false,
    ): String {
        val isNegative = allowNegative && raw.startsWith('-')
        val unsigned = if (isNegative) raw.drop(1) else raw
        val cleaned = if (isZeroDecimal(currencyCode)) {
            unsigned.filter(Char::isDigit).take(MAX_INTEGER_DIGITS)
        } else {
            sanitizeDecimalUnsigned(unsigned)
        }
        return if (isNegative) "-$cleaned" else cleaned
    }

    private fun sanitizeDecimalUnsigned(unsigned: String): String {
        val sb = StringBuilder()
        var hasDot = false
        var intDigits = 0
        var decDigits = 0
        for (ch in unsigned) {
            when {
                ch.isDigit() -> {
                    if (!hasDot && intDigits < MAX_INTEGER_DIGITS) {
                        sb.append(ch)
                        intDigits++
                    } else if (hasDot && decDigits < 2) {
                        sb.append(ch)
                        decDigits++
                    }
                }
                (ch == '.' || ch == ',') && !hasDot -> {
                    if (sb.isEmpty()) {
                        sb.append('0')
                        intDigits = 1
                    }
                    sb.append('.')
                    hasDot = true
                }
            }
        }
        return sb.toString()
    }

    /**
     * Parses a user-entered string in [currencyCode] to minor-unit [Money] (1/100 major unit).
     */
    fun parseToMoney(
        raw: String,
        currencyCode: String = "VND",
        allowZero: Boolean = false,
        allowNegative: Boolean = false,
    ): Money? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null

        val isNegative = trimmed.startsWith('-')
        if (isNegative && !allowNegative) return null
        val magnitudeStr = if (isNegative) trimmed.drop(1).trimStart() else trimmed
        if (magnitudeStr.isEmpty()) return null

        val absMoney = parseUnsignedMagnitude(magnitudeStr, currencyCode, allowZero = allowZero || isNegative)
            ?: return null
        if (isNegative && absMoney.isZero() && !allowZero) return null
        return if (isNegative) -absMoney else absMoney
    }

    private fun parseUnsignedMagnitude(
        magnitudeStr: String,
        currencyCode: String,
        allowZero: Boolean,
    ): Money? {
        if (isZeroDecimal(currencyCode)) {
            if (magnitudeStr.any { !it.isDigit() }) return null
            val whole = magnitudeStr.toLongOrNull() ?: return null
            val minWhole = if (allowZero) 0L else 1L
            if (whole < minWhole || whole > Money.MAX_MAJOR_UNITS) return null
            return Money(whole * 100L)
        }

        val normalized = magnitudeStr.replace(',', '.')
        if (!DECIMAL_AMOUNT_REGEX.matches(normalized)) return null
        val decimal = normalized.toBigDecimalOrNull() ?: return null
        val centsDecimal = decimal.movePointRight(2)
        val validSign = if (allowZero) centsDecimal >= BigDecimal.ZERO else centsDecimal > BigDecimal.ZERO
        if (!validSign || centsDecimal > MAX_CENTS_DECIMAL) return null
        return try {
            Money(centsDecimal.longValueExact())
        } catch (_: ArithmeticException) {
            null
        }
    }

    /**
     * Formats stored minor units (`amountInCents`) into an exact editable text-field value.
     */
    fun formatForInput(amountInCents: Long, currencyCode: String): String {
        if (isZeroDecimal(currencyCode)) {
            return (amountInCents / 100L).toString()
        }
        val sign = if (amountInCents < 0L) "-" else ""
        val absCents = if (amountInCents == Long.MIN_VALUE) return "0" else abs(amountInCents)
        val whole = absCents / 100L
        val frac = absCents % 100L
        return if (frac == 0L) {
            "$sign$whole"
        } else {
            "$sign$whole.${frac.toString().padStart(2, '0')}"
        }
    }
}
