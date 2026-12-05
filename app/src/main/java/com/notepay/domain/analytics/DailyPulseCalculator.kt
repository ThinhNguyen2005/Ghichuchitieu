package com.notepay.domain.analytics

import com.notepay.domain.model.CurrencyConverter
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.util.StreakTrackerHelper
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.isoDayNumber
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.datetime.toLocalDateTime
import java.math.BigDecimal
import kotlin.time.Instant

data class DailyPulseDay(
    val date: LocalDate,
    val logged: Boolean,
    val isToday: Boolean,
    val isFuture: Boolean,
)

data class DailyPulse(
    val streakDays: Int,
    val loggedToday: Boolean,
    val todayExpenseVndCents: Long,
    val todayTransactionCount: Int,
    val week: List<DailyPulseDay>,
    val todayIncomeVndCents: Long = 0L,
    val latestTransactionLabel: String? = null,
) {
    val loggedDaysThisWeek: Int
        get() = week.count { it.logged }
}

object DailyPulseCalculator {

    private const val DAYS_IN_WEEK = 7

    fun calculate(
        occurredAt: List<Instant>,
        todayTransactions: List<Transaction>,
        walletCurrencyById: Map<Long, String>,
        vndRates: Map<String, BigDecimal>?,
        today: LocalDate,
        zone: TimeZone,
    ): DailyPulse {
        val streakDays = StreakTrackerHelper.calculateStreak(occurredAt, today, zone)
        val loggedDates = occurredAt.mapTo(HashSet()) { it.toLocalDateTime(zone).date }
        val loggedToday = today in loggedDates

        val monday = today.minus(DatePeriod(days = today.dayOfWeek.isoDayNumber - 1))
        val week = List(DAYS_IN_WEEK) { offset ->
            val date = monday.plus(DatePeriod(days = offset))
            DailyPulseDay(
                date = date,
                logged = date in loggedDates,
                isToday = date == today,
                isFuture = date > today,
            )
        }

        val effectiveTodayTransactions = todayTransactions.filter { tx ->
            !tx.isInternalTransfer && tx.occurredAt.toLocalDateTime(zone).date == today
        }
        val todayExpenseVndCents = sumVndCents(effectiveTodayTransactions, TransactionType.EXPENSE, walletCurrencyById, vndRates)
        val todayIncomeVndCents = sumVndCents(effectiveTodayTransactions, TransactionType.INCOME, walletCurrencyById, vndRates)
        val latestTransactionLabel = effectiveTodayTransactions
            .maxByOrNull { it.occurredAt }
            ?.let { tx -> tx.note.trim().takeIf { it.isNotBlank() } ?: tx.category.displayName }

        return DailyPulse(
            streakDays = streakDays,
            loggedToday = loggedToday,
            todayExpenseVndCents = todayExpenseVndCents,
            todayTransactionCount = effectiveTodayTransactions.size,
            week = week,
            todayIncomeVndCents = todayIncomeVndCents,
            latestTransactionLabel = latestTransactionLabel,
        )
    }

    private fun sumVndCents(
        transactions: List<Transaction>,
        type: TransactionType,
        walletCurrencyById: Map<Long, String>,
        vndRates: Map<String, BigDecimal>?,
    ): Long = transactions
        .asSequence()
        .filter { it.type == type }
        .sumOf { tx ->
            CurrencyConverter.convertToVndCents(
                amountCents = tx.amount.amountInCents,
                fromCurrency = walletCurrencyById[tx.walletId] ?: "VND",
                rates = vndRates,
            )
        }
}
