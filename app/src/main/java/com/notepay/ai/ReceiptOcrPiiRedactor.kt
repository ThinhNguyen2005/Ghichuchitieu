package com.notepay.ai

/**
 * Redacts sensitive personal and banking metadata from raw receipt OCR text before
 * any optional cloud AI request leaves the device.
 */
object ReceiptOcrPiiRedactor {
    const val MAX_REDACTED_LENGTH = 1200

    private const val REDACTED_BALANCE = "[REDACTED_BALANCE]"
    private const val REDACTED_REF = "[REDACTED_REF]"
    private const val REDACTED_PHONE = "[REDACTED_PHONE]"
    private const val REDACTED_ACCOUNT = "[REDACTED_ACCOUNT]"

    private val BALANCE_LINE_REGEX = Regex(
        """(?imu)^.*(?:số\s*dư|so\s*du|\bsd\b|\bsd\s*kh[aả]\s*d[uụ]ng\b|balance|available\s*balance).*$""",
    )

    private val TRANSACTION_REF_REGEX = Regex(
        """(?iu)\b(?:FT|REF|TRACE|S[OỐ]\s*GD|M[AÃ]\s*GD)\s*[:#-]?\s*[A-Z0-9-]{6,}\b""",
    )

    private val VN_PHONE_REGEX = Regex(
        """(?<!\d)(?:\+?84|0)(?:[.\-\s]?\d){9}(?!\d|:)""",
    )

    private val MASKED_CARD_PREFIX_REGEX = Regex(
        """(?<![A-Za-z0-9])(?:\d{2,6}[\s-]?){1,3}(?:[*]{2,6}|[xX]{4,6})(?:[\s-]?[*xX]{2,6})*(?:[\s-]?\d{1,4})?(?![A-Za-z0-9])""",
    )

    private val MASKED_SUFFIX_ACCOUNT_REGEX = Regex(
        """(?<![A-Za-z0-9*])[*xX]{4,}[\s-]?\d{3,6}(?![A-Za-z0-9])""",
    )

    private val GROUPED_CARD_REGEX = Regex(
        """(?<!\d)\d{4}(?:[\s-]\d{4}){3}(?!\d)""",
    )

    private val RAW_ACCOUNT_REGEX = Regex(
        """(?<![\d.,])\d{9,19}(?![\d.,])""",
    )

    private val CURRENCY_SUFFIX_REGEX = Regex(
        """(?iu)^\s*(?:VND|VNĐ|USD|đ|₫)(?![A-Za-z])""",
    )

    private val CURRENCY_PREFIX_REGEX = Regex(
        """(?iu)(?:VND|VNĐ|USD|đ|₫)\s*[+-]?\s*$""",
    )

    private val SIGNED_PREFIX_REGEX = Regex(
        """[+-]\s*$""",
    )

    private val CURRENCY_CONTEXT_REGEX = Regex(
        """(?iu)(?:VND|VNĐ|USD|đ|₫|\bps\s*:|số\s*tiền|so\s*tien|amount)""",
    )

    private val EXCESSIVE_BLANK_LINES_REGEX = Regex("""\n{3,}""")

    fun redact(rawOcrText: String): String {
        if (rawOcrText.isBlank()) return ""

        var sanitized = rawOcrText.replace("\r\n", "\n").replace('\r', '\n')
        sanitized = BALANCE_LINE_REGEX.replace(sanitized, REDACTED_BALANCE)
        sanitized = TRANSACTION_REF_REGEX.replace(sanitized, REDACTED_REF)
        sanitized = VN_PHONE_REGEX.replace(sanitized, REDACTED_PHONE)
        sanitized = MASKED_CARD_PREFIX_REGEX.replace(sanitized, REDACTED_ACCOUNT)
        sanitized = MASKED_SUFFIX_ACCOUNT_REGEX.replace(sanitized, REDACTED_ACCOUNT)
        sanitized = GROUPED_CARD_REGEX.replace(sanitized, REDACTED_ACCOUNT)
        sanitized = redactRawAccounts(sanitized)

        val normalized = sanitized
            .lines()
            .joinToString("\n") { it.trimEnd() }
            .let { EXCESSIVE_BLANK_LINES_REGEX.replace(it, "\n\n") }
            .trim()

        return if (normalized.length > MAX_REDACTED_LENGTH) {
            normalized.take(MAX_REDACTED_LENGTH)
        } else {
            normalized
        }
    }

    private fun redactRawAccounts(text: String): String {
        return RAW_ACCOUNT_REGEX.replace(text) { match ->
            if (isCurrencyAmountMatch(text, match.range.first, match.range.last + 1)) {
                match.value
            } else {
                REDACTED_ACCOUNT
            }
        }
    }

    private fun isCurrencyAmountMatch(text: String, startIndex: Int, endIndex: Int): Boolean {
        val after = text.substring(endIndex)
        if (CURRENCY_SUFFIX_REGEX.containsMatchIn(after)) {
            return true
        }
        val lineStart = text.lastIndexOf('\n', startIndex - 1).let { if (it < 0) 0 else it + 1 }
        val lineEnd = text.indexOf('\n', endIndex).let { if (it < 0) text.length else it }
        val beforeOnLine = text.substring(lineStart, startIndex)
        if (CURRENCY_PREFIX_REGEX.containsMatchIn(beforeOnLine)) {
            return true
        }
        if (SIGNED_PREFIX_REGEX.containsMatchIn(beforeOnLine)) {
            val line = text.substring(lineStart, lineEnd)
            if (CURRENCY_CONTEXT_REGEX.containsMatchIn(line)) {
                return true
            }
        }
        return false
    }
}
