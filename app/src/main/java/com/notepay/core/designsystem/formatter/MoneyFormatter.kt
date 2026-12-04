package com.notepay.core.designsystem.formatter

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import com.notepay.domain.model.CurrencyConverter
import com.notepay.domain.money.Money
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.math.abs

@Immutable
data class MoneyFormatConfig(
    val currencyCode: String = "VND",
    val symbolPosition: String = "after",
    val thousandSeparator: String = "dot",
    val ratePerVnd: BigDecimal = BigDecimal.ONE,
)

/**
 * Thread-safe Money Formatter for Vietnamese Locale & Custom currency formatting.
 *
 * Ví dụ: Money(1_000_000_00) → "1.000.000 đ"
 */
object MoneyFormatter {

    /** Chuỗi che số tiền dùng chung cho mọi màn hình có nút "Ẩn số tiền". */
    const val MASK = "••••••"
    private var currentConfig by mutableStateOf(MoneyFormatConfig())

    val config: MoneyFormatConfig
        get() = currentConfig

    fun symbolForCode(code: String): String = when (code.uppercase(Locale.ROOT)) {
        "USD" -> "$"
        "EUR" -> "€"
        "JPY" -> "¥"
        "GBP" -> "£"
        "KRW" -> "₩"
        "SGD" -> "S$"
        "THB" -> "฿"
        else -> "đ"
    }

    fun updateConfig(
        currencyCode: String = currentConfig.currencyCode,
        symbolPosition: String = currentConfig.symbolPosition,
        thousandSeparator: String = currentConfig.thousandSeparator,
        ratePerVnd: BigDecimal = currentConfig.ratePerVnd,
    ) {
        val next = MoneyFormatConfig(
            currencyCode = currencyCode,
            symbolPosition = symbolPosition,
            thousandSeparator = thousandSeparator,
            ratePerVnd = ratePerVnd,
        )
        if (next != currentConfig) {
            Snapshot.withMutableSnapshot {
                currentConfig = next
            }
        }
    }

    fun resetToDefault() = updateConfig("VND", "after", "dot", BigDecimal.ONE)

    /**
     * Formats Money using the active user currency, live conversion rate, and separator configuration.
     * Thread-safe per call.
     */
    fun format(money: Money): String {
        val cfg = currentConfig
        val isConverting = !cfg.currencyCode.equals("VND", ignoreCase = true) &&
            cfg.ratePerVnd.compareTo(BigDecimal.ONE) != 0
        val decimalDigits = if (isConverting &&
            cfg.currencyCode.uppercase(Locale.ROOT) !in CurrencyConverter.zeroDecimalCurrencies
        ) {
            2
        } else {
            0
        }
        return formatCustom(
            money = money,
            currencySymbol = symbolForCode(cfg.currencyCode),
            symbolPosition = cfg.symbolPosition,
            thousandSeparator = cfg.thousandSeparator,
            ratePerVnd = cfg.ratePerVnd,
            decimalDigits = decimalDigits,
        )
    }

    /** Format hoặc che số tiền theo cờ [showAmounts] của tuỳ chọn riêng tư trên màn hình. */
    fun format(money: Money, showAmounts: Boolean): String =
        if (showAmounts) format(money) else MASK

    /**
     * Formats Money with custom currency symbol, position, grouping separator, and optional VND rate conversion.
     */
    fun formatCustom(
        money: Money,
        currencySymbol: String = "đ",
        symbolPosition: String = "after",
        thousandSeparator: String = "dot",
        ratePerVnd: BigDecimal = BigDecimal.ONE,
        decimalDigits: Int = 0,
    ): String {
        val groupingChar = if (thousandSeparator == "comma") ',' else '.'
        val decimalChar = if (groupingChar == '.') ',' else '.'
        val symbols = DecimalFormatSymbols(Locale.ROOT).apply {
            groupingSeparator = groupingChar
            decimalSeparator = decimalChar
        }

        val formattedNumber = if (ratePerVnd.compareTo(BigDecimal.ONE) == 0 && decimalDigits == 0) {
            DecimalFormat("#,##0", symbols).format(money.amountInCents / 100L)
        } else {
            val converted = BigDecimal(money.amountInCents)
                .divide(centsDivisor, 6, RoundingMode.HALF_UP)
                .multiply(ratePerVnd)
                .setScale(decimalDigits, RoundingMode.HALF_UP)
            if (converted.compareTo(BigDecimal.ZERO) == 0) {
                DecimalFormat("#,##0", symbols).format(0)
            } else {
                val pattern = if (decimalDigits > 0) "#,##0.${"0".repeat(decimalDigits)}" else "#,##0"
                DecimalFormat(pattern, symbols).format(converted)
            }
        }

        return if (symbolPosition == "before") {
            if (formattedNumber.startsWith("-")) {
                "-$currencySymbol${formattedNumber.removePrefix("-")}"
            } else {
                "$currencySymbol$formattedNumber"
            }
        } else {
            "$formattedNumber $currencySymbol"
        }
    }

    /** Compact: 1.5M, 250K, 1.2B (or $50, €1.5K, ¥6.2K when configured for foreign currency). */
    fun formatCompact(
        money: Money,
        locale: Locale = Locale.getDefault(),
    ): String {
        val cfg = currentConfig
        val converted = convertedMajorDecimal(money, cfg)
        val sign = if (converted < BigDecimal.ZERO) "-" else ""
        val absValue = converted.abs().toDouble()
        val isForeign = !cfg.currencyCode.equals("VND", ignoreCase = true)
        val useVietnameseUnits = !isForeign && locale.language.equals("vi", ignoreCase = true)
        val isZeroDecimal = !isForeign ||
            cfg.currencyCode.uppercase(Locale.ROOT) in CurrencyConverter.zeroDecimalCurrencies

        val magnitude = formatCompactMagnitude(
            absValue = absValue,
            useVietnameseUnits = useVietnameseUnits,
            isZeroDecimal = isZeroDecimal,
        )
        return applyCompactCurrencySymbol(sign, magnitude, cfg, isForeign)
    }

    /**
     * Compact calendar units (for example, 6500 ₫ → 6k, 1.25M ₫ → 1.3Tr).
     * Applies active currency conversion & symbol when currency != VND, and K/M/B when locale != vi.
     */
    fun formatCompactVietnamese(
        money: Money,
        locale: Locale = Locale.forLanguageTag("vi"),
    ): String {
        val cfg = currentConfig
        val isForeign = !cfg.currencyCode.equals("VND", ignoreCase = true)
        if (!isForeign && locale.language.equals("vi", ignoreCase = true)) {
            val dong = money.amountInCents / 100L
            val sign = if (dong < 0L) "-" else ""
            val absDong = abs(dong)
            val body = when {
                absDong < 1_000L -> absDong.toString()
                absDong < 1_000_000L -> "${absDong / 1_000L}k"
                else -> {
                    val millions = absDong / 1_000_000.0
                    if (millions % 1.0 == 0.0) {
                        "${millions.toInt()}Tr"
                    } else {
                        String.format(Locale.US, "%.1fTr", millions)
                    }
                }
            }
            return "$sign$body"
        }
        return formatCompact(money, locale)
    }
}

private val centsDivisor = BigDecimal(100)

private fun convertedMajorDecimal(money: Money, cfg: MoneyFormatConfig): BigDecimal {
    val isConverting = !cfg.currencyCode.equals("VND", ignoreCase = true) &&
        cfg.ratePerVnd.compareTo(BigDecimal.ONE) != 0
    val major = BigDecimal.valueOf(money.amountInCents)
        .divide(centsDivisor, 6, RoundingMode.HALF_UP)
    return if (isConverting) major.multiply(cfg.ratePerVnd) else major
}

private fun formatCompactMagnitude(
    absValue: Double,
    useVietnameseUnits: Boolean,
    isZeroDecimal: Boolean,
): String {
    val billionUnit = if (useVietnameseUnits) "Tỷ" else "B"
    val millionUnit = if (useVietnameseUnits) "Tr" else "M"
    return when {
        absValue >= 1_000_000_000.0 -> formatCompactScaled(absValue / 1_000_000_000.0, billionUnit)
        absValue >= 1_000_000.0 -> formatCompactScaled(absValue / 1_000_000.0, millionUnit)
        absValue >= 1_000.0 -> formatCompactScaled(absValue / 1_000.0, "K")
        isZeroDecimal || absValue == 0.0 -> String.format(Locale.US, "%.0f", absValue)
        else -> String.format(Locale.US, "%.2f", absValue).removeSuffix(".00")
    }
}

private fun formatCompactScaled(scaled: Double, unit: String): String =
    String.format(Locale.US, "%.1f", scaled).removeSuffix(".0") + unit

private fun applyCompactCurrencySymbol(
    sign: String,
    magnitude: String,
    cfg: MoneyFormatConfig,
    isForeign: Boolean,
): String {
    if (!isForeign) return "$sign$magnitude"
    val symbol = MoneyFormatter.symbolForCode(cfg.currencyCode)
    return if (cfg.symbolPosition == "before") {
        "$sign$symbol$magnitude"
    } else {
        "$sign$magnitude $symbol"
    }
}
