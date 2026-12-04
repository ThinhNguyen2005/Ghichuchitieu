package com.notepay.core.designsystem.formatter

import kotlinx.datetime.LocalDate

object TransactionDateLabelFormatter {
    fun format(
        target: LocalDate,
        today: LocalDate,
        todayPrefix: String,
        yesterdayPrefix: String,
        monthSuffixFormat: String,
        monthNames: Array<String>? = null,
    ): String {
        val prefix = when (today.toEpochDays() - target.toEpochDays()) {
            0L -> todayPrefix
            1L -> yesterdayPrefix
            else -> ""
        }
        val normalizedPrefix = if (prefix.isNotBlank() && !prefix.endsWith(' ')) {
            "$prefix "
        } else {
            prefix
        }
        val monthIndex = target.month.ordinal
        val monthLabel = monthNames?.getOrNull(monthIndex)
            ?: monthSuffixFormat.format(monthIndex + 1)
        return "$normalizedPrefix${target.day} $monthLabel"
    }
}
