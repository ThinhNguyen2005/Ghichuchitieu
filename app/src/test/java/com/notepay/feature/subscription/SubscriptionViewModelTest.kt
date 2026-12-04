package com.notepay.feature.subscription

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import com.notepay.MainDispatcherRule
import com.notepay.R
import com.notepay.core.designsystem.feedback.FeedbackDuration
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.domain.TestData
import com.notepay.domain.model.Subscription
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.money.Money
import com.notepay.domain.repository.SubscriptionRepository
import com.notepay.domain.repository.TransactionRepository
import com.notepay.domain.repository.WalletRepository
import com.notepay.domain.usecase.AddTransactionUseCase
import com.notepay.feature.subscription.main.SubscriptionViewModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import org.junit.Rule
import org.junit.Test
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class SubscriptionViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private fun createViewModel(
        subsFlow: MutableStateFlow<List<Subscription>> = MutableStateFlow(emptyList()),
        subRepo: SubscriptionRepository = mockk(relaxed = true) {
            every { observeAll() } returns subsFlow
            every { observeUpcoming(any()) } returns flowOf(emptyList())
        },
        txRepo: TransactionRepository = mockk(relaxed = true) {
            every { observeByRange(any(), any()) } returns flowOf(emptyList())
        },
        addTransactionUseCase: AddTransactionUseCase? = null,
        walletRepository: WalletRepository? = null,
        clock: Clock = fixedClock(TestData.NOW),
        timeZone: TimeZone = TimeZone.UTC,
    ): SubscriptionViewModel {
        val context = mockk<Context>(relaxed = true) {
            every { getString(R.string.feedback_subscription_saved) } returns "Sub saved"
            every { getString(R.string.feedback_subscription_save_failed) } returns "Sub save failed"
            every { getString(R.string.feedback_subscription_deleted) } returns "Sub deleted"
            every { getString(R.string.feedback_subscription_restored) } returns "Sub restored"
            every { getString(R.string.feedback_subscription_renewed) } returns "Sub renewed"
            every { getString(R.string.feedback_subscription_renew_failed) } returns "Sub renew failed"
            every { getString(R.string.feedback_undo) } returns "Undo"
            every { getString(R.string.action_retry) } returns "Retry"
        }
        return SubscriptionViewModel(
            subscriptionRepository = subRepo,
            transactionRepository = txRepo,
            context = context,
            savedStateHandle = SavedStateHandle(),
            addTransactionUseCase = addTransactionUseCase,
            walletRepository = walletRepository,
            clock = clock,
            timeZone = timeZone,
        )
    }

    private fun fixedClock(instant: Instant): Clock = object : Clock {
        override fun now(): Instant = instant
    }

    @Test
    fun `saveSubscription emits Error with Retry on failure and Success on retry`() = runTest {
        val subRepo = mockk<SubscriptionRepository>(relaxed = true) {
            every { observeAll() } returns flowOf(emptyList())
            every { observeUpcoming(any()) } returns flowOf(emptyList())
        }
        coEvery { subRepo.upsert(any()) } throws IllegalStateException("db locked") andThen 1L
        val vm = createViewModel(subRepo = subRepo)
        vm.onNameChanged("Netflix")
        vm.onAmountChanged("260000")

        vm.feedback.test {
            vm.saveSubscription()
            val err = awaitItem()
            assertThat(err.type).isEqualTo(FeedbackType.Error)
            assertThat(err.actionLabel).isEqualTo("Retry")

            err.onAction?.invoke()
            val ok = awaitItem()
            assertThat(ok.type).isEqualTo(FeedbackType.Success)
            assertThat(ok.message).isEqualTo("Sub saved")
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `deleteSubscription emits Success with Undo and restores on Undo`() = runTest {
        val sub = Subscription(
            id = 12L,
            name = "iCloud",
            amount = Money.fromMajorUnit(19_000L),
            category = "subscription",
            nextDueDate = Instant.fromEpochMilliseconds(1_800_000_000_000L),
            repeatMonths = 1,
            remindDaysBefore = 3,
            note = "",
        )
        val subsFlow = MutableStateFlow(listOf(sub))
        val subRepo = mockk<SubscriptionRepository>(relaxed = true) {
            every { observeAll() } returns subsFlow
            every { observeUpcoming(any()) } returns flowOf(emptyList())
        }
        val vm = createViewModel(subsFlow = subsFlow, subRepo = subRepo)
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.state.collect {}
        }

        vm.feedback.test {
            vm.deleteSubscription(12L)
            val fb = awaitItem()
            assertThat(fb.type).isEqualTo(FeedbackType.Success)
            assertThat(fb.duration).isEqualTo(FeedbackDuration.Long)
            assertThat(fb.actionLabel).isEqualTo("Undo")

            fb.onAction?.invoke()
            val restored = awaitItem()
            assertThat(restored.type).isEqualTo(FeedbackType.Success)
            assertThat(restored.message).isEqualTo("Sub restored")
            cancelAndIgnoreRemainingEvents()
        }
        coVerify(exactly = 1) { subRepo.delete(12L) }
        coVerify(exactly = 1) { subRepo.upsert(match { it.id == 0L && it.name == "iCloud" }) }
        collector.cancel()
    }

    @Test
    fun `showAddDialog with prefill populates form and persists into SavedStateHandle`() {
        val subRepo = mockk<SubscriptionRepository>(relaxed = true) {
            every { observeAll() } returns flowOf(emptyList())
            every { observeUpcoming(any()) } returns flowOf(emptyList())
        }
        val txRepo = mockk<TransactionRepository>(relaxed = true) {
            every { observeByRange(any(), any()) } returns flowOf(emptyList())
        }
        val context = mockk<Context>(relaxed = true)
        val handle = SavedStateHandle()
        val firstVm = SubscriptionViewModel(subRepo, txRepo, context, handle)

        firstVm.showAddDialog(
            prefillName = "  Cà phê 50% / sáng  ",
            prefillAmountCents = 45_000_00L,
        )

        val current = firstVm.dialogState.value
        assertThat(current.isVisible).isTrue()
        assertThat(current.name).isEqualTo("Cà phê 50% / sáng")
        assertThat(current.amountInput).isEqualTo("45000")
        assertThat(current.canSave).isTrue()

        val restoredVm = SubscriptionViewModel(subRepo, txRepo, context, handle)
        val restored = restoredVm.dialogState.value
        assertThat(restored.isVisible).isTrue()
        assertThat(restored.name).isEqualTo("Cà phê 50% / sáng")
        assertThat(restored.amountInput).isEqualTo("45000")
    }

    @Test
    fun `renewSubscription advances nextDueDate by repeatMonths and emits Success`() = runTest {
        val currentDue = Instant.parse("2026-09-15T10:00:00Z")
        val sub = Subscription(
            id = 21L,
            name = "Spotify",
            amount = Money.fromMajorUnit(59_000L),
            category = "entertainment",
            nextDueDate = currentDue,
            repeatMonths = 3,
            remindDaysBefore = 3,
            note = "Family",
        )
        val subRepo = mockk<SubscriptionRepository>(relaxed = true) {
            every { observeAll() } returns flowOf(listOf(sub))
            every { observeUpcoming(any()) } returns flowOf(emptyList())
        }
        val txRepo = mockk<TransactionRepository>(relaxed = true) {
            every { observeByRange(any(), any()) } returns flowOf(emptyList())
        }
        val walletRepo = mockk<WalletRepository>(relaxed = true)
        val addTransaction = AddTransactionUseCase(txRepo, walletRepo, mainDispatcherRule.testDispatcher)
        val vm = createViewModel(
            subRepo = subRepo,
            txRepo = txRepo,
            addTransactionUseCase = addTransaction,
            walletRepository = walletRepo,
        )

        vm.feedback.test {
            vm.renewSubscription(sub, recordExpense = false)
            val fb = awaitItem()
            assertThat(fb.type).isEqualTo(FeedbackType.Success)
            assertThat(fb.message).isEqualTo("Sub renewed")
            cancelAndIgnoreRemainingEvents()
        }

        val expectedNextDue = currentDue.plus(3, DateTimeUnit.MONTH, TimeZone.UTC)
        coVerify(exactly = 1) { subRepo.updateNextDueDate(21L, expectedNextDue) }
        coVerify(exactly = 0) { txRepo.upsert(any()) }
    }

    @Test
    fun `renewSubscription with recordExpense true records expense on active wallet`() = runTest {
        val currentDue = Instant.parse("2026-09-15T10:00:00Z")
        val sub = Subscription(
            id = 22L,
            name = "Netflix",
            amount = Money.fromMajorUnit(260_000L),
            category = "entertainment",
            nextDueDate = currentDue,
            repeatMonths = 1,
            remindDaysBefore = 3,
            note = "",
        )
        val activeWallet = TestData.wallet(id = 4L, name = "Main")
        val subRepo = mockk<SubscriptionRepository>(relaxed = true) {
            every { observeAll() } returns flowOf(listOf(sub))
            every { observeUpcoming(any()) } returns flowOf(emptyList())
        }
        val walletRepo = mockk<WalletRepository>(relaxed = true) {
            every { observeActive() } returns flowOf(activeWallet)
            coEvery { getById(4L) } returns activeWallet
        }
        val capturedTx = slot<Transaction>()
        val txRepo = mockk<TransactionRepository>(relaxed = true) {
            every { observeByRange(any(), any()) } returns flowOf(emptyList())
            coEvery { upsert(capture(capturedTx)) } returns 99L
        }
        val addTransaction = AddTransactionUseCase(txRepo, walletRepo, mainDispatcherRule.testDispatcher)

        val vm = createViewModel(
            subRepo = subRepo,
            txRepo = txRepo,
            addTransactionUseCase = addTransaction,
            walletRepository = walletRepo,
        )

        vm.feedback.test {
            vm.renewSubscription(sub, recordExpense = true)
            val fb = awaitItem()
            assertThat(fb.type).isEqualTo(FeedbackType.Success)
            cancelAndIgnoreRemainingEvents()
        }

        val expectedNextDue = currentDue.plus(1, DateTimeUnit.MONTH, TimeZone.UTC)
        coVerify(exactly = 1) { subRepo.updateNextDueDate(22L, expectedNextDue) }
        coVerify(exactly = 1) { txRepo.upsert(any()) }
        assertThat(capturedTx.captured.type).isEqualTo(TransactionType.EXPENSE)
        assertThat(capturedTx.captured.amount).isEqualTo(sub.amount)
        assertThat(capturedTx.captured.walletId).isEqualTo(4L)
        assertThat(capturedTx.captured.note).isEqualTo("Netflix")
    }

    @Test
    fun `refreshTimeWindow updates upcoming query after midnight rollover`() = runTest {
        var currentInstant = Instant.parse("2026-09-15T23:55:00Z")
        val mutableClock = object : Clock {
            override fun now(): Instant = currentInstant
        }
        val day2Upcoming = Subscription(
            id = 30L,
            name = "iCloud+",
            amount = Money.fromMajorUnit(19_000L),
            category = "internet",
            nextDueDate = Instant.parse("2026-09-23T00:00:00Z"),
            repeatMonths = 1,
            remindDaysBefore = 3,
        )
        val observedLimits = mutableListOf<Instant>()
        val subRepo = mockk<SubscriptionRepository>(relaxed = true) {
            every { observeAll() } returns flowOf(listOf(day2Upcoming))
            every { observeUpcoming(capture(observedLimits)) } answers {
                val limit = firstArg<Instant>()
                if (day2Upcoming.nextDueDate <= limit) flowOf(listOf(day2Upcoming)) else flowOf(emptyList())
            }
        }
        val vm = createViewModel(subRepo = subRepo, clock = mutableClock, timeZone = TimeZone.UTC)

        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.state.collect {}
        }

        assertThat(vm.state.value.upcomingSubscriptions).isEmpty()
        assertThat(observedLimits.last()).isEqualTo(Instant.parse("2026-09-15T23:55:00Z") + 7.days)

        currentInstant = Instant.parse("2026-09-16T00:05:00Z")
        vm.refreshTimeWindow()

        assertThat(observedLimits.last()).isEqualTo(Instant.parse("2026-09-16T00:05:00Z") + 7.days)
        assertThat(vm.state.value.upcomingSubscriptions).containsExactly(day2Upcoming)
        collector.cancel()
    }

    @Test
    fun `state queries bounded 12-month transaction range instead of observeAll`() = runTest {
        val now = Instant.parse("2026-09-15T10:00:00Z")
        val expectedStartMs = now.minus(12, DateTimeUnit.MONTH, TimeZone.UTC).toEpochMilliseconds()
        val txRepo = mockk<TransactionRepository>(relaxed = true) {
            every { observeByRange(any(), any()) } returns flowOf(emptyList())
        }
        val vm = createViewModel(txRepo = txRepo, clock = fixedClock(now), timeZone = TimeZone.UTC)

        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.state.collect {}
        }

        verify(exactly = 1) { txRepo.observeByRange(expectedStartMs, Long.MAX_VALUE) }
        verify(exactly = 0) { txRepo.observeAll() }
        collector.cancel()
    }
}
