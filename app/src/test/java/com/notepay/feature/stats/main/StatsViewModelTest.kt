package com.notepay.feature.stats.main

import android.content.Context
import androidx.lifecycle.viewModelScope
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import com.notepay.MainDispatcherRule
import com.notepay.ai.OnDeviceBudgetAdvisor
import com.notepay.data.datastore.AdvisorFeedbackStore
import com.notepay.domain.TestData
import com.notepay.domain.analytics.AdvisorAvailability
import com.notepay.domain.analytics.PeriodBarBucketKind
import com.notepay.domain.analytics.StatsRange
import com.notepay.domain.model.Category
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.model.Wallet
import com.notepay.domain.money.Money
import com.notepay.domain.repository.SubscriptionRepository
import com.notepay.domain.repository.TransactionRepository
import com.notepay.domain.repository.WalletRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import org.junit.After
import org.junit.Rule
import org.junit.Test
import kotlin.time.Clock
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class StatsViewModelTest {

    private val viewModelJobs = mutableListOf<Job>()

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @After
    fun clearViewModels() = runTest(mainDispatcherRule.testDispatcher) {
        viewModelJobs.forEach { it.cancelAndJoin() }
    }

    private class MutableClock(var current: Instant) : Clock {
        override fun now(): Instant = current
    }

    private companion object {
        val FIXED_NOW: Instant = Instant.parse("2026-09-15T10:00:00Z")
    }

    @Test
    fun `state populates periodExpenseBars and filters dynamically when category is selected`() = runTest {
        val clock = MutableClock(FIXED_NOW)
        val now = clock.now()
        val today = now.toLocalDateTime(TimeZone.currentSystemDefault()).date
        val wallet = TestData.wallet(id = 1L)
        val foodTx = TestData.transaction(
            id = 1L,
            amount = Money(90_000_00L),
            type = TransactionType.EXPENSE,
            category = Category.FOOD,
            occurredAt = now,
            walletId = 1L,
        )
        val coffeeTx = TestData.transaction(
            id = 2L,
            amount = Money(35_000_00L),
            type = TransactionType.EXPENSE,
            category = Category.COFFEE,
            occurredAt = now,
            walletId = 1L,
        )
        val salaryTx = TestData.transaction(
            id = 3L,
            amount = Money(5_000_000_00L),
            type = TransactionType.INCOME,
            category = Category.SALARY,
            occurredAt = now,
            walletId = 1L,
        )

        val vm = createViewModel(
            transactions = listOf(foodTx, coffeeTx, salaryTx),
            wallets = listOf(wallet),
            clock = clock,
        )

        vm.state.test {
            var current = awaitItem()
            while (current.isLoading) {
                current = awaitItem()
            }

            val todayIndex = today.day - 1
            assertThat(current.periodExpenseBars).isNotEmpty()
            assertThat(current.periodExpenseBars[todayIndex].bucketKind).isEqualTo(PeriodBarBucketKind.DAY_OF_MONTH)
            assertThat(current.periodExpenseBars[todayIndex].amount).isEqualTo(Money(125_000_00L))
            assertThat(current.periodIncomeBars[todayIndex].amount).isEqualTo(Money(5_000_000_00L))

            vm.selectCategory(Category.FOOD)
            var filtered = awaitItem()
            while (filtered.selectedCategory != Category.FOOD) {
                filtered = awaitItem()
            }
            assertThat(filtered.periodExpenseBars[todayIndex].amount).isEqualTo(Money(90_000_00L))

            vm.selectRange(StatsRange.WEEK)
            var weekState = awaitItem()
            while (
                weekState.currentPeriod?.range != StatsRange.WEEK ||
                weekState.selectedCategory != null
            ) {
                weekState = awaitItem()
            }
            assertThat(weekState.selectedCategory as Category?).isNull()
            assertThat(weekState.periodExpenseBars).hasSize(7)
            assertThat(weekState.periodExpenseBars.map { it.bucketKind }.distinct())
                .containsExactly(PeriodBarBucketKind.WEEKDAY)
            assertThat(weekState.periodExpenseBars.sumOf { it.amount.amountInCents })
                .isEqualTo(125_000_00L)

            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `walletFilter_alwaysTracksPrimaryActiveWallet_inSingleCurrency`() = runTest {
        val clock = MutableClock(FIXED_NOW)
        val now = clock.now()
        val wallet1 = TestData.wallet(id = 1L, name = "Tiền mặt").copy(isActive = true)
        val wallet2 = TestData.wallet(id = 2L, name = "Ngân hàng").copy(isActive = false)
        val tx1 = TestData.transaction(
            id = 1L,
            amount = Money(90_000_00L),
            type = TransactionType.EXPENSE,
            category = Category.FOOD,
            occurredAt = now,
            walletId = 1L,
        )
        val tx2 = TestData.transaction(
            id = 2L,
            amount = Money(40_000_00L),
            type = TransactionType.EXPENSE,
            category = Category.COFFEE,
            occurredAt = now,
            walletId = 2L,
        )

        val vm = createViewModel(
            transactions = listOf(tx1, tx2),
            wallets = listOf(wallet1, wallet2),
            clock = clock,
        )

        vm.state.test {
            var current = awaitItem()
            while (current.isLoading) {
                current = awaitItem()
            }

            assertThat(current.selectedWallet?.id).isEqualTo(1L)
            assertThat(current.totalExpense).isEqualTo(Money(90_000_00L))

            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `walletFilter_autoSelectsPrimaryWallet_whenMultipleCurrencies`() = runTest {
        val clock = MutableClock(FIXED_NOW)
        val now = clock.now()
        val vndWallet = TestData.wallet(id = 1L, name = "Tiền mặt")
        val usdWallet = TestData.wallet(id = 2L, name = "USD Wallet").copy(
            isActive = false,
            currencyCode = "USD",
        )
        val vndTx = TestData.transaction(
            id = 1L,
            amount = Money(90_000_00L),
            type = TransactionType.EXPENSE,
            category = Category.FOOD,
            occurredAt = now,
            walletId = 1L,
        )
        val usdTx = TestData.transaction(
            id = 2L,
            amount = Money(50_00L),
            type = TransactionType.EXPENSE,
            category = Category.COFFEE,
            occurredAt = now,
            walletId = 2L,
        )

        val vm = createViewModel(
            transactions = listOf(vndTx, usdTx),
            wallets = listOf(vndWallet, usdWallet),
            clock = clock,
        )

        vm.state.test {
            var current = awaitItem()
            while (current.isLoading) {
                current = awaitItem()
            }

            assertThat(current.selectedWallet?.id).isEqualTo(1L)
            assertThat(current.totalExpense).isEqualTo(Money(90_000_00L))

            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `refreshDateAnchor updates current day bucket across midnight rollover`() = runTest {
        val zone = TimeZone.currentSystemDefault()
        val beforeMidnight = LocalDateTime(2026, 9, 15, 23, 55).toInstant(zone)
        val afterMidnight = LocalDateTime(2026, 9, 16, 0, 5).toInstant(zone)
        val clock = MutableClock(beforeMidnight)
        val wallet = TestData.wallet(id = 1L)
        val tx = TestData.transaction(
            id = 1L,
            amount = Money(120_000_00L),
            type = TransactionType.EXPENSE,
            category = Category.FOOD,
            occurredAt = beforeMidnight,
            walletId = 1L,
        )

        val vm = createViewModel(
            transactions = listOf(tx),
            wallets = listOf(wallet),
            clock = clock,
        )

        vm.state.test {
            var current = awaitItem()
            while (current.isLoading) {
                current = awaitItem()
            }
            assertThat(current.periodExpenseBars[14].isCurrentBucket).isTrue()
            assertThat(current.periodExpenseBars[15].isCurrentBucket).isFalse()

            clock.current = afterMidnight
            vm.refreshDateAnchor()

            var updated = awaitItem()
            while (!updated.periodExpenseBars[15].isCurrentBucket) {
                updated = awaitItem()
            }
            assertThat(updated.periodExpenseBars[14].isCurrentBucket).isFalse()
            assertThat(updated.periodExpenseBars[15].isCurrentBucket).isTrue()

            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `refreshDateAnchor advances month period across month boundary rollover`() = runTest {
        val zone = TimeZone.currentSystemDefault()
        val sepEnd = LocalDateTime(2026, 9, 30, 23, 55).toInstant(zone)
        val octStart = LocalDateTime(2026, 10, 1, 0, 5).toInstant(zone)
        val clock = MutableClock(sepEnd)
        val wallet = TestData.wallet(id = 1L)
        val tx = TestData.transaction(
            id = 1L,
            amount = Money(50_000_00L),
            type = TransactionType.EXPENSE,
            category = Category.FOOD,
            occurredAt = sepEnd,
            walletId = 1L,
        )

        val vm = createViewModel(
            transactions = listOf(tx),
            wallets = listOf(wallet),
            clock = clock,
        )

        vm.state.test {
            var current = awaitItem()
            while (current.isLoading) {
                current = awaitItem()
            }
            assertThat(current.currentPeriod?.start).isEqualTo(LocalDate(2026, 9, 1))

            clock.current = octStart
            vm.refreshDateAnchor()

            var updated = awaitItem()
            while (updated.currentPeriod?.start != LocalDate(2026, 10, 1)) {
                updated = awaitItem()
            }
            assertThat(updated.isCurrentMonth).isTrue()

            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `bounded query uses observeByRange for monthly view and observeAll for all time`() = runTest {
        val clock = MutableClock(FIXED_NOW)
        val wallet = TestData.wallet(id = 1L)
        val tx = TestData.transaction(
            id = 1L,
            amount = Money(75_000_00L),
            type = TransactionType.EXPENSE,
            category = Category.FOOD,
            occurredAt = FIXED_NOW,
            walletId = 1L,
        )
        val older = TestData.transaction(
            id = 2L,
            amount = Money(25_000_00L),
            type = TransactionType.EXPENSE,
            category = Category.FOOD,
            occurredAt = Instant.parse("2022-05-15T10:00:00Z"),
            walletId = 1L,
        )
        val allStarted = CompletableDeferred<Unit>()
        val allRows = CompletableDeferred<List<Transaction>>()
        val txRepo = mockk<TransactionRepository> {
            every { observeByRange(any(), any()) } returns flowOf(listOf(tx))
            every { observeAll() } returns flow {
                allStarted.complete(Unit)
                emit(allRows.await())
            }
        }
        val vm = createViewModel(
            transactions = listOf(tx),
            wallets = listOf(wallet),
            clock = clock,
            transactionRepoOverride = txRepo,
        )

        vm.state.test {
            var current = awaitItem()
            while (current.isLoading) {
                current = awaitItem()
            }
            verify(atLeast = 1) { txRepo.observeByRange(any(), Long.MAX_VALUE) }
            verify(exactly = 0) { txRepo.observeAll() }

            vm.selectRange(StatsRange.ALL)
            var allState = awaitItem()
            while (allState.currentPeriod?.range != StatsRange.ALL) {
                allState = awaitItem()
            }
            // The expanded query is genuinely suspended here. The new period
            // must not be presented as a completed total using the monthly rows.
            assertThat(allState.isLoading).isTrue()
            assertThat(allState.transactions).isEmpty()
            allStarted.await()
            verify(atLeast = 1) { txRepo.observeAll() }
            allRows.complete(listOf(tx, older))

            var loaded = awaitItem()
            while (loaded.isLoading || loaded.currentPeriod?.range != StatsRange.ALL) {
                loaded = awaitItem()
            }
            assertThat(loaded.totalExpense).isEqualTo(Money(100_000_00L))
            assertThat(loaded.transactions.map { it.id }).containsExactly(1L, 2L)

            vm.selectRange(StatsRange.MONTH)
            var monthly = awaitItem()
            while (monthly.isLoading || monthly.currentPeriod?.range != StatsRange.MONTH) {
                monthly = awaitItem()
            }
            assertThat(monthly.totalExpense).isEqualTo(Money(75_000_00L))
            assertThat(monthly.transactions.map { it.id }).containsExactly(1L)

            cancelAndIgnoreRemainingEvents()
        }
    }

    private fun createViewModel(
        transactions: List<Transaction>,
        wallets: List<Wallet>,
        clock: Clock = MutableClock(FIXED_NOW),
        transactionRepoOverride: TransactionRepository? = null,
    ): StatsViewModel {
        val txRepo = transactionRepoOverride ?: mockk<TransactionRepository> {
            every { observeByRange(any(), any()) } returns flowOf(transactions)
            every { observeAll() } returns flowOf(transactions)
        }
        val walletRepo = mockk<WalletRepository> {
            every { observeAll() } returns flowOf(wallets)
        }
        val subRepo = mockk<SubscriptionRepository> {
            every { observeAll() } returns flowOf(emptyList())
        }
        val feedbackStore = mockk<AdvisorFeedbackStore> {
            every { feedbacks } returns flowOf(emptyMap())
        }
        val budgetAdvisor = mockk<OnDeviceBudgetAdvisor> {
            coEvery { availability() } returns AdvisorAvailability.STATISTICAL_ONLY
        }
        val context = mockk<Context>(relaxed = true)

        return StatsViewModel(
            transactionRepo = txRepo,
            walletRepo = walletRepo,
            subscriptionRepo = subRepo,
            advisorFeedbackStore = feedbackStore,
            context = context,
            budgetAdvisor = budgetAdvisor,
            clock = clock,
        ).also { viewModel ->
            viewModelJobs += checkNotNull(viewModel.viewModelScope.coroutineContext[Job])
        }
    }
}
