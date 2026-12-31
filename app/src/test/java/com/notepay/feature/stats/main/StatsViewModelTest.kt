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
import com.notepay.domain.analytics.AdvisorProvider
import com.notepay.domain.analytics.BudgetAdvisorResult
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
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import org.junit.After
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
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
                weekState.isLoading ||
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
            while (updated.isLoading || !updated.periodExpenseBars[15].isCurrentBucket) {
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
            while (updated.isLoading || updated.currentPeriod?.start != LocalDate(2026, 10, 1)) {
                updated = awaitItem()
            }
            assertThat(updated.isCurrentMonth).isTrue()
            assertThat(updated.totalExpense).isEqualTo(Money.ZERO)
            assertThat(updated.hasAnyTransactions).isTrue()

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

    @Test
    fun `bounded empty history does not prevent older transactions from appearing in ALL`() = runTest {
        val older = TestData.transaction(
            id = 2L,
            amount = Money(25_000_00L),
            type = TransactionType.EXPENSE,
            occurredAt = Instant.parse("2022-05-15T10:00:00Z"),
            walletId = 1L,
        )
        val repo = mockk<TransactionRepository> {
            every { observeByRange(any(), any()) } returns flowOf(emptyList())
            every { observeAll() } returns flowOf(listOf(older))
        }
        val vm = createViewModel(emptyList(), listOf(TestData.wallet(id = 1L)), transactionRepoOverride = repo)
        vm.state.test {
            var state = awaitItem()
            while (state.isLoading) state = awaitItem()
            assertThat(state.currentPeriod?.range).isEqualTo(StatsRange.MONTH)
            assertThat(state.hasAnyTransactions).isFalse()
            assertThat(state.totalExpense).isEqualTo(Money.ZERO)

            vm.selectRange(StatsRange.ALL)
            state = awaitItem()
            while (state.isLoading || state.currentPeriod?.range != StatsRange.ALL) state = awaitItem()
            assertThat(state.hasAnyTransactions).isTrue()
            assertThat(state.totalExpense).isEqualTo(Money(25_000_00L))
            assertThat(state.transactions.map { it.id }).containsExactly(2L)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `switching back while all time query is suspended rejects its late rows`() = runTest {
        val tx = TestData.transaction(
            id = 1L,
            amount = Money(75_000_00L),
            type = TransactionType.EXPENSE,
            occurredAt = FIXED_NOW,
            walletId = 1L,
        )
        val older = tx.copy(id = 2L, amount = Money(25_000_00L), occurredAt = Instant.parse("2022-05-15T10:00:00Z"))
        val allStarted = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val allRows = CompletableDeferred<List<Transaction>>()
        val freshMonthly = tx.copy(id = 3L, amount = Money(80_000_00L))
        val monthlyStarted = CompletableDeferred<Unit>()
        val monthlyRows = CompletableDeferred<List<Transaction>>()
        val monthlyQueries = AtomicInteger()
        val repo = mockk<TransactionRepository> {
            every { observeByRange(any(), any()) } answers {
                if (monthlyQueries.incrementAndGet() == 1) {
                    flowOf(listOf(tx))
                } else {
                    flow {
                        monthlyStarted.complete(Unit)
                        emit(monthlyRows.await())
                    }
                }
            }
            every { observeAll() } returns flow {
                try {
                    allStarted.complete(Unit)
                    emit(allRows.await())
                } finally {
                    cancelled.complete(Unit)
                }
            }
        }
        val vm = createViewModel(listOf(tx), listOf(TestData.wallet(id = 1L)), transactionRepoOverride = repo)

        vm.state.test {
            var monthly = awaitItem()
            while (monthly.isLoading) monthly = awaitItem()
            assertThat(monthly.totalExpense).isEqualTo(Money(75_000_00L))

            vm.selectRange(StatsRange.ALL)
            var pending = awaitItem()
            while (pending.currentPeriod?.range != StatsRange.ALL) pending = awaitItem()
            assertThat(pending.isLoading).isTrue()
            allStarted.await()

            vm.selectRange(StatsRange.MONTH)
            cancelled.await()
            allRows.complete(listOf(tx, older))
            monthly = awaitItem()
            while (monthly.currentPeriod?.range != StatsRange.MONTH) monthly = awaitItem()
            // The second query must start, and stale rows from the first identical
            // range must not appear as complete while its replacement is suspended.
            assertThat(monthly.isLoading).isTrue()
            assertThat(monthly.transactions).isEmpty()
            monthlyStarted.await()
            verify(exactly = 2) { repo.observeByRange(any(), Long.MAX_VALUE) }
            assertThat(vm.state.value.currentPeriod?.range).isEqualTo(StatsRange.MONTH)
            assertThat(vm.state.value.isLoading).isTrue()
            monthlyRows.complete(listOf(freshMonthly))
            monthly = awaitItem()
            while (monthly.isLoading || monthly.currentPeriod?.range != StatsRange.MONTH) monthly = awaitItem()
            assertThat(monthly.totalExpense).isEqualTo(Money(80_000_00L))
            assertThat(monthly.transactions.map { it.id }).containsExactly(3L)

            vm.selectRange(StatsRange.ALL)
            var loaded = awaitItem()
            while (loaded.isLoading || loaded.currentPeriod?.range != StatsRange.ALL) loaded = awaitItem()
            assertThat(loaded.totalExpense).isEqualTo(Money(100_000_00L))
            assertThat(loaded.transactions.map { it.id }).containsExactly(1L, 2L)
            verify(exactly = 2) { repo.observeAll() }
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `noncooperative all time cleanup cannot expose stale month or late all rows`() = runTest {
        val tx = TestData.transaction(
            id = 1L,
            amount = Money(75_000_00L),
            type = TransactionType.EXPENSE,
            occurredAt = FIXED_NOW,
            walletId = 1L,
        )
        val older = tx.copy(id = 2L, amount = Money(25_000_00L), occurredAt = Instant.parse("2022-05-15T10:00:00Z"))
        val fresh = tx.copy(id = 3L, amount = Money(80_000_00L))
        val allStarted = CompletableDeferred<Unit>()
        val cancelledAll = CompletableDeferred<Unit>()
        val releaseAll = CompletableDeferred<List<Transaction>>()
        val attemptedLateEmit = CompletableDeferred<Unit>()
        val finishedAll = CompletableDeferred<Unit>()
        val monthlyStarted = CompletableDeferred<Unit>()
        val monthlyRows = CompletableDeferred<List<Transaction>>()
        val monthlyQueries = AtomicInteger()
        val repo = mockk<TransactionRepository> {
            every { observeByRange(any(), Long.MAX_VALUE) } answers {
                if (monthlyQueries.incrementAndGet() == 1) flowOf(listOf(tx)) else flow {
                    monthlyStarted.complete(Unit)
                    emit(monthlyRows.await())
                }
            }
            every { observeAll() } returns flow {
                try {
                    allStarted.complete(Unit)
                    awaitCancellation()
                } finally {
                    cancelledAll.complete(Unit)
                    try {
                        // Model a source which does not finish its work promptly
                        // when flatMapLatest cancels it. The old rows arrive late.
                        val late = withContext(NonCancellable) { releaseAll.await() }
                        attemptedLateEmit.complete(Unit)
                        // Emit in the original canceled context, not NonCancellable:
                        // ordinary Flow enforces cancellation and context preservation.
                        emit(late)
                    } finally {
                        finishedAll.complete(Unit)
                    }
                }
            }
        }
        val vm = createViewModel(listOf(tx), listOf(TestData.wallet(id = 1L)), transactionRepoOverride = repo)
        try {
            vm.state.test {
                var state = awaitItem()
                while (state.isLoading) state = awaitItem()
                assertThat(state.transactions.map { it.id }).containsExactly(1L)
                vm.selectRange(StatsRange.ALL)
                while (state.currentPeriod?.range != StatsRange.ALL) state = awaitItem()
                assertThat(state.isLoading).isTrue()
                allStarted.await()

                vm.selectRange(StatsRange.MONTH)
                cancelledAll.await()
                while (state.currentPeriod?.range != StatsRange.MONTH) state = awaitItem()
                assertThat(state.isLoading).isTrue()
                assertThat(state.transactions).isEmpty()
                assertThat(vm.state.value.isLoading).isTrue()
                assertThat(attemptedLateEmit.isCompleted).isFalse()
                assertThat(finishedAll.isCompleted).isFalse()
                assertThat(monthlyStarted.isCompleted).isFalse()
                verify(exactly = 1) { repo.observeByRange(any(), Long.MAX_VALUE) }

                releaseAll.complete(listOf(tx, older))
                attemptedLateEmit.await()
                finishedAll.await()
                monthlyStarted.await()
                verify(exactly = 2) { repo.observeByRange(any(), Long.MAX_VALUE) }
                assertThat(vm.state.value.isLoading).isTrue()
                assertThat(vm.state.value.transactions).isEmpty()

                monthlyRows.complete(listOf(fresh))
                do {
                    state = awaitItem()
                    assertThat(state.currentPeriod?.range).isEqualTo(StatsRange.MONTH)
                    if (state.isLoading) {
                        assertThat(state.transactions).isEmpty()
                    } else {
                        assertThat(state.transactions.map { it.id }).containsExactly(3L)
                        assertThat(state.totalExpense).isEqualTo(Money(80_000_00L))
                    }
                } while (state.isLoading)
                verify(exactly = 1) { repo.observeAll() }
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            releaseAll.complete(listOf(tx, older))
            monthlyRows.complete(listOf(fresh))
        }
    }

    @Test
    fun `same bounded range across category and week selections reuses its query`() = runTest {
        val tx = TestData.transaction(
            id = 1L,
            amount = Money(75_000_00L),
            type = TransactionType.EXPENSE,
            category = Category.FOOD,
            occurredAt = FIXED_NOW,
            walletId = 1L,
        )
        val repo = mockk<TransactionRepository> {
            every { observeByRange(any(), Long.MAX_VALUE) } returns flowOf(listOf(tx))
            every { observeAll() } returns flowOf(listOf(tx))
        }
        val vm = createViewModel(listOf(tx), listOf(TestData.wallet(id = 1L)), transactionRepoOverride = repo)
        vm.state.test {
            var loaded = awaitItem()
            while (loaded.isLoading) loaded = awaitItem()
            vm.selectCategory(Category.FOOD)
            while (loaded.selectedCategory != Category.FOOD) loaded = awaitItem()
            vm.selectRange(StatsRange.WEEK)
            while (loaded.isLoading || loaded.currentPeriod?.range != StatsRange.WEEK) loaded = awaitItem()
            assertThat(loaded.selectedCategory).isNull()
            assertThat(loaded.totalExpense).isEqualTo(Money(75_000_00L))
            verify(exactly = 1) { repo.observeByRange(any(), Long.MAX_VALUE) }
            verify(exactly = 0) { repo.observeAll() }
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `advice from old period session cannot replace fresh advice for identical monthly input`() = runTest {
        val tx = TestData.transaction(
            id = 1L,
            amount = Money(75_000_00L),
            type = TransactionType.EXPENSE,
            category = Category.FOOD,
            occurredAt = FIXED_NOW,
            walletId = 1L,
        )
        val firstStarted = CompletableDeferred<Unit>()
        val firstResult = CompletableDeferred<BudgetAdvisorResult>()
        val fresh = BudgetAdvisorResult("New advice", "Fresh result", AdvisorProvider.STATISTICAL_FALLBACK)
        val stale = fresh.copy(title = "Old advice")
        var calls = 0
        val advisor = mockk<OnDeviceBudgetAdvisor> {
            coEvery { availability() } returns AdvisorAvailability.STATISTICAL_ONLY
            coEvery { generate(any()) } coAnswers {
                calls++
                if (calls == 1) {
                    firstStarted.complete(Unit)
                    firstResult.await()
                } else {
                    fresh
                }
            }
        }
        val vm = createViewModel(listOf(tx), listOf(TestData.wallet(id = 1L)), budgetAdvisorOverride = advisor)

        vm.state.test {
            var monthly = awaitItem()
            while (monthly.isLoading) monthly = awaitItem()
            assertThat(monthly.isCurrentMonth).isTrue()
            vm.generateLocalAdvice()
            firstStarted.await()

            vm.selectRange(StatsRange.ALL)
            var all = awaitItem()
            while (all.currentPeriod?.range != StatsRange.ALL || all.isLoading) all = awaitItem()
            assertThat(all.localAdvisor.status).isEqualTo(LocalAdvisorStatus.NOT_REQUESTED)
            assertThat(all.localAdvisor.result).isNull()

            vm.selectRange(StatsRange.MONTH)
            monthly = awaitItem()
            while (monthly.currentPeriod?.range != StatsRange.MONTH || monthly.isLoading) monthly = awaitItem()
            assertThat(monthly.localAdvisor.status).isEqualTo(LocalAdvisorStatus.NOT_REQUESTED)
            vm.generateLocalAdvice()
            var ready = awaitItem()
            while (ready.localAdvisor.status != LocalAdvisorStatus.READY) ready = awaitItem()
            assertThat(ready.localAdvisor.result).isEqualTo(fresh)
            coVerify(exactly = 2) { advisor.generate(any()) }

            firstResult.complete(stale)
            // Both advisor continuations run on the test Main dispatcher.
            runCurrent()
            assertThat(vm.state.value.localAdvisor.result).isEqualTo(fresh)
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    private fun createViewModel(
        transactions: List<Transaction>,
        wallets: List<Wallet>,
        clock: Clock = MutableClock(FIXED_NOW),
        transactionRepoOverride: TransactionRepository? = null,
        budgetAdvisorOverride: OnDeviceBudgetAdvisor? = null,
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
        val budgetAdvisor = budgetAdvisorOverride ?: mockk<OnDeviceBudgetAdvisor> {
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
