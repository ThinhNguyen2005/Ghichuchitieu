package com.notepay.domain.money

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

/** Result of parsing user text into Money */
sealed interface MoneyParseResult {
    data class Success(val money: Money, val sanitizedInput: String) : MoneyParseResult
    data class InvalidInput(val rawInput: String, val reason: String) : MoneyParseResult
}

/** Unified Currency & Input Parsing Engine */
object CurrencyParserEngine {
    private val MAX_CENTS_DECIMAL = BigDecimal.valueOf(Long.MAX_VALUE)
    private val MULTIPLIER_K = BigDecimal("1000")
    private val MULTIPLIER_M = BigDecimal("1000000")
    private val MULTIPLIER_B = BigDecimal("1000000000")

    private val LEADING_CURRENCY_REGEX = Regex(
        """^(s\$|vnđ|vnd|đồng|dong|usd|eur|gbp|jpy|krw|sgd|thb|[₫đ$€£¥₩฿])\s*""",
        RegexOption.IGNORE_CASE,
    )
    private val TRAILING_CURRENCY_REGEX = Regex(
        """\s*(s\$|vnđ|vnd|đồng|dong|usd|eur|gbp|jpy|krw|sgd|thb|[₫đ$€£¥₩฿])$""",
        RegexOption.IGNORE_CASE,
    )
    private val FOREIGN_DECIMAL_CURRENCY_TOKENS = setOf(
        "usd", "eur", "gbp", "sgd", "thb", "$", "s$", "€", "£", "฿",
    )
    private val SHORTHAND_REGEX = Regex(
        """^([\d.,\s]+?)\s*(k|m|tr|b|tỷ|ty)$""",
        RegexOption.IGNORE_CASE,
    )
    private val THOUSANDS_DOT_REGEX = Regex("""^\d{1,3}(?:\.\d{3})+$""")
    private val THOUSANDS_COMMA_REGEX = Regex("""^\d{1,3}(?:,\d{3})+$""")
    private val SINGLE_DOT_THOUSANDS_REGEX = Regex("""^\d{1,3}\.\d{3}$""")
    private val SINGLE_COMMA_THOUSANDS_REGEX = Regex("""^\d{1,3},\d{3}$""")
    private val NUMERIC_ONLY_REGEX = Regex("""^[\d.,\s]+$""")

    private data class CurrencyStripResult(
        val text: String,
        val isForeignDecimalCurrency: Boolean,
    )

    /**
     * Standardizes parsing raw string input into a valid Money object using exact [BigDecimal] math.
     * Handles:
     * - Leading/trailing currency codes & symbols (VND, đ, $, USD, EUR, S$, ...)
     * - Thousands separators (., whitespace) & 2-decimal foreign amounts ("$12.50", "12.50 USD")
     * - Shorthand multipliers ("50k đ", "1.5M VND", "2tr", "1.5 tỷ")
     * - Spoken Vietnamese slang ("2 củ", "nửa triệu", "80k5")
     * - Overflow protection & negative sign handling
     */
    fun parseInputText(input: String): MoneyParseResult {
        val trimmed = input.trim()
        if (trimmed.isBlank()) {
            return MoneyParseResult.InvalidInput(input, "Số tiền không được để trống")
        }

        var isNegative = trimmed.startsWith("-")
        var working = trimmed.removePrefix("-").removePrefix("+").trim()

        val stripped = stripCurrencyTokens(working)
        working = stripped.text
        if (!isNegative && working.startsWith("-")) {
            isNegative = true
            working = working.removePrefix("-").trim()
        } else if (working.startsWith("+")) {
            working = working.removePrefix("+").trim()
        }

        if (working.isBlank()) {
            return MoneyParseResult.InvalidInput(input, "Không tìm thấy số tiền hợp lệ")
        }

        val shorthandMatch = SHORTHAND_REGEX.matchEntire(working)
        if (shorthandMatch == null && working.any(Char::isLetter)) {
            val vnSingleMatch = VietnameseAmountParser.parseSingle(working)
            if (vnSingleMatch != null && vnSingleMatch in 1L..Money.MAX_MAJOR_UNITS) {
                val unsignedCents = Math.multiplyExact(vnSingleMatch, 100L)
                val signedCents = if (isNegative) -unsignedCents else unsignedCents
                return MoneyParseResult.Success(
                    money = Money(signedCents),
                    sanitizedInput = vnSingleMatch.toString(),
                )
            }
            return MoneyParseResult.InvalidInput(input, "Định dạng số không hợp lệ")
        }

        val (rawNumeric, multiplier) = if (shorthandMatch != null) {
            val suffix = shorthandMatch.groupValues[2].lowercase(Locale.ROOT)
            val mult = when (suffix) {
                "k" -> MULTIPLIER_K
                "m", "tr" -> MULTIPLIER_M
                "b", "tỷ", "ty" -> MULTIPLIER_B
                else -> BigDecimal.ONE
            }
            shorthandMatch.groupValues[1] to mult
        } else {
            if (!NUMERIC_ONLY_REGEX.matches(working)) {
                return MoneyParseResult.InvalidInput(input, "Định dạng số không hợp lệ")
            }
            working to BigDecimal.ONE
        }

        val normalizedNumber = normalizeNumericPart(
            rawNumeric = rawNumeric,
            hasMultiplier = multiplier > BigDecimal.ONE,
            isForeignDecimalCurrency = stripped.isForeignDecimalCurrency,
        ) ?: return MoneyParseResult.InvalidInput(input, "Định dạng số không hợp lệ")

        val parsedDecimal = normalizedNumber.toBigDecimalOrNull()
            ?: return MoneyParseResult.InvalidInput(input, "Định dạng số không hợp lệ")

        val exactCents = parsedDecimal
            .multiply(multiplier)
            .movePointRight(2)
            .setScale(0, RoundingMode.HALF_UP)

        if (exactCents <= BigDecimal.ZERO || exactCents > MAX_CENTS_DECIMAL) {
            return MoneyParseResult.InvalidInput(input, "Số tiền quá lớn hoặc không hợp lệ")
        }

        val unsignedCents = exactCents.longValueExact()
        val finalCents = if (isNegative) -unsignedCents else unsignedCents
        return MoneyParseResult.Success(
            money = Money(finalCents),
            sanitizedInput = formatSanitizedInput(unsignedCents),
        )
    }

    /** Parses raw OCR or QR payload string into Money */
    fun parseOcrOrQrPayload(rawPayload: String): MoneyParseResult {
        val digitsOnly = rawPayload.filter { it.isDigit() || it == '.' || it == ',' }
        return parseInputText(digitsOnly)
    }

    private fun stripCurrencyTokens(raw: String): CurrencyStripResult {
        var current = raw.trim()
        var isForeignDecimal = false
        while (current.isNotEmpty()) {
            val match = LEADING_CURRENCY_REGEX.find(current)
                ?: TRAILING_CURRENCY_REGEX.find(current)
                ?: break
            val token = match.groupValues[1].lowercase(Locale.ROOT)
            if (token in FOREIGN_DECIMAL_CURRENCY_TOKENS) isForeignDecimal = true
            current = current.removeRange(match.range).trim()
        }
        return CurrencyStripResult(text = current, isForeignDecimalCurrency = isForeignDecimal)
    }

    private fun normalizeNumericPart(
        rawNumeric: String,
        hasMultiplier: Boolean,
        isForeignDecimalCurrency: Boolean,
    ): String? {
        val compact = rawNumeric.filterNot(Char::isWhitespace)
        if (compact.isEmpty() || compact.none(Char::isDigit)) return null

        val dotCount = compact.count { it == '.' }
        val commaCount = compact.count { it == ',' }

        return when {
            hasMultiplier -> normalizeShorthandNumber(compact, dotCount, commaCount)
            dotCount > 0 && commaCount > 0 -> normalizeMixedSeparators(compact)
            dotCount > 1 -> compact.takeIf { THOUSANDS_DOT_REGEX.matches(it) }?.replace(".", "")
            commaCount > 1 -> compact.takeIf { THOUSANDS_COMMA_REGEX.matches(it) }?.replace(",", "")
            commaCount == 1 -> {
                if (SINGLE_COMMA_THOUSANDS_REGEX.matches(compact)) {
                    compact.replace(",", "")
                } else {
                    compact.replace(',', '.')
                }
            }
            dotCount == 1 -> {
                if (!isForeignDecimalCurrency && SINGLE_DOT_THOUSANDS_REGEX.matches(compact)) {
                    compact.replace(".", "")
                } else {
                    compact
                }
            }
            else -> compact
        }
    }

    private fun normalizeShorthandNumber(compact: String, dotCount: Int, commaCount: Int): String? = when {
        dotCount > 0 && commaCount > 0 -> normalizeMixedSeparators(compact)
        dotCount > 1 -> compact.takeIf { THOUSANDS_DOT_REGEX.matches(it) }?.replace(".", "")
        commaCount > 1 -> compact.takeIf { THOUSANDS_COMMA_REGEX.matches(it) }?.replace(",", "")
        else -> compact.replace(',', '.')
    }

    private fun normalizeMixedSeparators(compact: String): String {
        val lastDot = compact.lastIndexOf('.')
        val lastComma = compact.lastIndexOf(',')
        return if (lastDot > lastComma) {
            compact.replace(",", "")
        } else {
            compact.replace(".", "").replace(',', '.')
        }
    }

    private fun formatSanitizedInput(unsignedCents: Long): String {
        if (unsignedCents % 100L == 0L) {
            return (unsignedCents / 100L).toString()
        }
        return BigDecimal.valueOf(unsignedCents)
            .movePointLeft(2)
            .setScale(2, RoundingMode.UNNECESSARY)
            .toPlainString()
    }
}
