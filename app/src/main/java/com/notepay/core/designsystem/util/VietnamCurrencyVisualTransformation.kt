package com.notepay.core.designsystem.util

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import com.notepay.core.designsystem.formatter.MoneyFormatter

/**
 * Formats numeric input dynamically using the active [MoneyFormatter.config] currency symbol,
 * symbol position (`before` / `after`), and grouping separator (`comma` / `dot`).
 * Example (default VND): `"5000000"` -> `"5.000.000 đ"`.
 * Example (USD before+comma): `"5000000"` -> `"$5,000,000"`.
 */
class VietnamCurrencyVisualTransformation : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        val originalText = text.text
        if (originalText.isEmpty()) {
            return TransformedText(text, OffsetMapping.Identity)
        }

        val cfg = MoneyFormatter.config
        val symbol = MoneyFormatter.symbolForCode(cfg.currencyCode)
        val isBefore = cfg.symbolPosition == "before"
        val groupingChar = if (cfg.thousandSeparator == "comma") ',' else '.'
        val prefix = if (isBefore) symbol else ""
        val suffix = if (isBefore) "" else " $symbol"

        val len = originalText.length
        val formatted = StringBuilder(prefix.length + len + len / 3 + suffix.length)
        formatted.append(prefix)

        val originalToTransformed = IntArray(len + 1)
        for (i in 0 until len) {
            if (i > 0 && (len - i) % 3 == 0) {
                formatted.append(groupingChar)
            }
            originalToTransformed[i] = formatted.length
            formatted.append(originalText[i])
        }
        val numberEndIdx = formatted.length
        originalToTransformed[len] = numberEndIdx
        formatted.append(suffix)

        val formattedString = formatted.toString()
        val transformedToOriginal = IntArray(formattedString.length + 1)
        var origIdx = 0
        for (t in 0 until formattedString.length) {
            while (origIdx < len && originalToTransformed[origIdx] < t) {
                origIdx++
            }
            transformedToOriginal[t] = if (t >= numberEndIdx) len else origIdx
        }
        transformedToOriginal[formattedString.length] = len

        val offsetMapping = object : OffsetMapping {
            override fun originalToTransformed(offset: Int): Int {
                if (offset <= 0) return originalToTransformed[0]
                if (offset >= len) return numberEndIdx
                return originalToTransformed[offset]
            }

            override fun transformedToOriginal(offset: Int): Int {
                if (offset <= 0) return 0
                if (offset >= formattedString.length) return len
                return transformedToOriginal[offset]
            }
        }

        return TransformedText(AnnotatedString(formattedString), offsetMapping)
    }
}
