package com.notepay.domain.analytics

import com.google.common.truth.Truth.assertThat
import com.notepay.domain.model.Category
import com.notepay.domain.model.CurrencyConverter
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.money.Money
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import org.junit.Test
import java.math.BigDecimal
import kotlin.time.Instant

class DailyPulseCalculatorTest {

    private val today = LocalDate(2026, 12, 2) // Wednesday
    private val zone = TimeZone.UTC

    private fun instantOn(date: LocalDate, hour: Int = 10): Instant =
        LocalDateTime(date, LocalTime(hour, 0)).toInstant(zone)

    private fun tx(
        id: Long,
        cents: Long,
        date: LocalDate = today,
        type: TransactionType = TransactionType.EXPENSE,
        walletId: Long = 1L,
        isInternalTransfer: Boolean = false,
    ): Transaction = Transaction(
        id = id,
        amount = Money(cents),
        type = type,
        category = Category.FOOD,
        note = "tx_$id",
        occurredAt = instantOn(date),
        walletId = walletId,
        isInternalTransfer = isInternalTransfer,
    )

    @Test
    fun calculate_returnsZeroStreakAndEmptyWeek_whenNoHistory() {
        val pulse = DailyPulseCalculator.calculate(
            occurredAt = emptyList(),
            todayTransactions = emptyList(),
            walletCurrencyById = emptyMap(),
            vndRates = null,
            today = today,
            zone = zone,
        )

        assertThat(pulse.streakDays).isEqualTo(0)
        assertThat(pulse.loggedToday).isFalse()
        assertThat(pulse.todayExpenseVndCents).isEqualTo(0L)
        assertThat(pulse.todayTransactionCount).isEqualTo(0)
        assertThat(pulse.loggedDaysThisWeek).isEqualTo(0)
        assertThat(pulse.week.map { it.date }).containsExactly(
            LocalDate(2026, 11, 30),
            LocalDate(2026, 12, 1),
            LocalDate(2026, 12, 2),
            LocalDate(2026, 12, 3),
            LocalDate(2026, 12, 4),
            LocalDate(2026, 12, 5),
            LocalDate(2026, 12, 6),
        ).inOrder()
        assertThat(pulse.week[2].isToday).isTrue()
        assertThat(pulse.week.subList(3, 7).all { it.isFuture }).isTrue()
    }

    @Test
    fun calculate_countsStreakAndMarksLoggedToday_whenLoggedTodayAndPreviousDays() {
        val mon = LocalDate(2026, 11, 30)
        val tue = LocalDate(2026, 12, 1)
        val wed = today
        val pulse = DailyPulseCalculator.calculate(
            occurredAt = listOf(instantOn(mon), instantOn(tue), instantOn(wed)),
            todayTransactions = emptyList(),
            walletCurrencyById = emptyMap(),
            vndRates = null,
            today = today,
            zone = zone,
        )

        assertThat(pulse.streakDays).isEqualTo(3)
        assertThat(pulse.loggedToday).isTrue()
        assertThat(pulse.loggedDaysThisWeek).isEqualTo(3)
        assertThat(pulse.week.map { it.logged })
            .containsExactly(true, true, true, false, false, false, false)
            .inOrder()
        assertThat(pulse.week[2].isToday).isTrue()
        assertThat(pulse.week.subList(3, 7).all { it.isFuture }).isTrue()
    }

    @Test
    fun calculate_keepsStreakButNotLoggedToday_whenOnlyYesterdayLogged() {
        val mon = LocalDate(2026, 11, 30)
        val tue = LocalDate(2026, 12, 1)
        val pulse = DailyPulseCalculator.calculate(
            occurredAt = listOf(instantOn(mon), instantOn(tue)),
            todayTransactions = emptyList(),
            walletCurrencyById = emptyMap(),
            vndRates = null,
            today = today,
            zone = zone,
        )

        assertThat(pulse.streakDays).isEqualTo(2)
        assertThat(pulse.loggedToday).isFalse()
        assertThat(pulse.loggedDaysThisWeek).isEqualTo(2)
        assertThat(pulse.week.map { it.logged })
            .containsExactly(true, true, false, false, false, false, false)
            .inOrder()
    }

    @Test
    fun calculate_sumsOnlyTodayExpenses_excludingTransfersIncomeAndOtherDays() {
        val yesterday = LocalDate(2026, 12, 1)
        val txs = listOf(
            tx(id = 1L, cents = 50_000_00L, date = today, type = TransactionType.EXPENSE),
            tx(id = 2L, cents = 25_000_00L, date = today, type = TransactionType.EXPENSE)
                .copy(occurredAt = instantOn(today, hour = 14), note = "Cà phê sữa"),
            tx(id = 3L, cents = 500_000_00L, date = today, type = TransactionType.INCOME),
            tx(id = 4L, cents = 100_000_00L, date = today, isInternalTransfer = true),
            tx(id = 5L, cents = 99_000_00L, date = yesterday, type = TransactionType.EXPENSE),
        )

        val pulse = DailyPulseCalculator.calculate(
            occurredAt = listOf(instantOn(today)),
            todayTransactions = txs,
            walletCurrencyById = mapOf(1L to "VND"),
            vndRates = null,
            today = today,
            zone = zone,
        )

        assertThat(pulse.todayExpenseVndCents).isEqualTo(75_000_00L)
        assertThat(pulse.todayIncomeVndCents).isEqualTo(500_000_00L)
        assertThat(pulse.todayTransactionCount).isEqualTo(3)
        assertThat(pulse.latestTransactionLabel).isEqualTo("Cà phê sữa")
    }

    @Test
    fun calculate_fallsBackToCategoryDisplayName_whenLatestNoteIsBlank() {
        val blankNoteTx = tx(id = 1L, cents = 30_000_00L, date = today).copy(note = "   ")

        val withTx = DailyPulseCalculator.calculate(
            occurredAt = listOf(instantOn(today)),
            todayTransactions = listOf(blankNoteTx),
            walletCurrencyById = mapOf(1L to "VND"),
            vndRates = null,
            today = today,
            zone = zone,
        )
        assertThat(withTx.latestTransactionLabel).isEqualTo(Category.FOOD.displayName)

        val emptyPulse = DailyPulseCalculator.calculate(
            occurredAt = emptyList(),
            todayTransactions = emptyList(),
            walletCurrencyById = emptyMap(),
            vndRates = null,
            today = today,
            zone = zone,
        )
        assertThat(emptyPulse.latestTransactionLabel).isNull()
    }

    @Test
    fun calculate_convertsForeignWalletExpenseToVnd_withRates() {
        val usdRates = mapOf("USD" to BigDecimal("0.00004"))
        val usdExpenseCents = 10_00L
        val expectedVndCents = CurrencyConverter.convertToVndCents(
            amountCents = usdExpenseCents,
            fromCurrency = "USD",
            rates = usdRates,
        )

        val pulse = DailyPulseCalculator.calculate(
            occurredAt = listOf(instantOn(today)),
            todayTransactions = listOf(tx(id = 1L, cents = usdExpenseCents, walletId = 2L)),
            walletCurrencyById = mapOf(2L to "USD"),
            vndRates = usdRates,
            today = today,
            zone = zone,
        )

        assertThat(pulse.todayExpenseVndCents).isEqualTo(expectedVndCents)
        assertThat(pulse.todayTransactionCount).isEqualTo(1)
    }
}
