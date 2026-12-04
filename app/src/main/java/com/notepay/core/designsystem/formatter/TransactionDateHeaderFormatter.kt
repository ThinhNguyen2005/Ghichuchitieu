package com.notepay.core.designsystem.formatter

import kotlinx.datetime.LocalDate
import kotlinx.datetime.number

/** Formats grouped transaction-list headers while leaving localized strings to the UI layer. */
object TransactionDateHeaderFormatter {
    fun format(
        target: LocalDate,
        today: LocalDate,
        todayFormat: String,
        yesterdayFormat: String,
        otherFormat: String,
        dayOfWeek: String,
        monthLabel: String? = null,
    ): String {
        val day = target.day
        val monthArg: Any = monthLabel ?: target.month.number
        return when (target.toEpochDays() - today.toEpochDays()) {
            0L -> todayFormat.format(day, monthArg)
            -1L -> yesterdayFormat.format(day, monthArg)
            else -> otherFormat.format(dayOfWeek, day, monthArg)
        }
    }
}
