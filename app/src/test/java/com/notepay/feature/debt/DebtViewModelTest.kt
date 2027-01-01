package com.notepay.feature.debt

import android.content.Context
import androidx.lifecycle.viewModelScope
import com.google.common.truth.Truth.assertThat
import com.notepay.MainDispatcherRule
import com.notepay.R
import com.notepay.core.designsystem.feedback.FeedbackDuration
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.domain.model.DebtDraftConflictException
import com.notepay.domain.model.DebtType
import com.notepay.domain.money.Money
import com.notepay.domain.repository.DebtRepository
import com.notepay.domain.repository.WalletRepository
import com.notepay.domain.usecase.debt.CreateDebtUseCase
import com.notepay.domain.usecase.debt.DebtSummary
import com.notepay.domain.usecase.debt.DeleteDebtUseCase
import com.notepay.domain.usecase.debt.GetDebtSummaryUseCase
import com.notepay.domain.usecase.debt.GetDebtsUseCase
import com.notepay.domain.usecase.debt.RecordDebtPaymentUseCase
import com.notepay.feature.debt.management.DebtUiEvent
import com.notepay.feature.debt.management.DebtViewModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DebtViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val getDebtsUseCase: GetDebtsUseCase = mockk(relaxed = true)
    private val getDebtSummaryUseCase: GetDebtSummaryUseCase = mockk(relaxed = true)
    private val createDebtUseCase: CreateDebtUseCase = mockk()
    private val recordDebtPaymentUseCase: RecordDebtPaymentUseCase = mockk()
    private val deleteDebtUseCase: DeleteDebtUseCase = mockk()
    private val debtRepository: DebtRepository = mockk(relaxed = true)
    private val walletRepository: WalletRepository = mockk(relaxed = true)
    private val context: Context = mockk(relaxed = true)

    @Before
    fun setup() {
        every { debtRepository.observeAll() } returns flowOf(emptyList())
        every { walletRepository.observeAll() } returns flowOf(emptyList())
        every { getDebtSummaryUseCase() } returns flowOf(
            DebtSummary(
                totalToCollect = Money.ZERO,
                totalToPay = Money.ZERO,
                netBalance = Money.ZERO,
                activeDebtsCount = 0,
                overdueCount = 0,
                dueTodayCount = 0,
            ),
        )
        every { context.getString(R.string.action_retry) } returns "Retry"
        every { context.getString(R.string.feedback_undo) } returns "Undo"
        every { context.getString(R.string.debt_create_failed) } returns "Create failed"
        every { context.getString(R.string.debt_delete_failed) } returns "Delete failed"
        every { context.getString(R.string.debt_delete_success) } returns "Debt deleted"
        every { context.getString(R.string.debt_mark_settled_failed) } returns "Settled update failed"
        every { context.getString(R.string.debt_marked_settled_success) } returns "Marked settled"
    }

    private fun createViewModel(): DebtViewModel = DebtViewModel(
        getDebtsUseCase = getDebtsUseCase,
        getDebtSummaryUseCase = getDebtSummaryUseCase,
        createDebtUseCase = createDebtUseCase,
        recordDebtPaymentUseCase = recordDebtPaymentUseCase,
        deleteDebtUseCase = deleteDebtUseCase,
        debtRepository = debtRepository,
        walletRepository = walletRepository,
        context = context,
    )

    @Test
    fun `createDebt success emits DebtCreated with created id`() = runTest {
        val viewModel = createViewModel()
        coEvery { createDebtUseCase(any(), any(), any(), any()) } returns Result.success(42L)

        val events = mutableListOf<DebtUiEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.events.collect { events += it }
        }

        viewModel.createDebt(
            personName = "Minh",
            phoneNumber = null,
            type = DebtType.LEND,
            amount = Money(500_000_00L),
            walletId = null,
            dueDate = null,
            note = "Lunch",
            draftId = "draft",
            syncWithWallet = false,
        )
        advanceUntilIdle()

        assertThat(events).containsExactly(DebtUiEvent.DebtCreated(42L, "draft"))
    }

    @Test
    fun `createDebt failure emits error feedback with retry action that retries creation`() = runTest {
        val viewModel = createViewModel()
        coEvery { createDebtUseCase(any(), any(), any(), any()) } returnsMany listOf(
            Result.failure(IllegalStateException("db error")),
            Result.success(77L),
        )

        val sheetFeedbacks = mutableListOf<UiFeedback>()
        val events = mutableListOf<DebtUiEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.createSheetFeedback("draft").collect { sheetFeedbacks += it }
        }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.events.collect { events += it }
        }

        viewModel.createDebt(
            personName = "Lan",
            phoneNumber = "0901234567",
            type = DebtType.BORROW,
            amount = Money(200_000_00L),
            walletId = 1L,
            dueDate = null,
            note = "Coffee",
            draftId = "draft",
            syncWithWallet = false,
        )
        advanceUntilIdle()

        assertThat(events).isEmpty()
        assertThat(sheetFeedbacks).hasSize(1)
        val feedback = sheetFeedbacks.single()
        assertThat(feedback.type).isEqualTo(FeedbackType.Error)
        assertThat(feedback.duration).isEqualTo(FeedbackDuration.Long)
        assertThat(feedback.actionLabel).isEqualTo("Retry")
        assertThat(feedback.message).isEqualTo("Create failed")

        feedback.onAction?.invoke()
        advanceUntilIdle()

        coVerify(exactly = 2) { createDebtUseCase(any(), any(), any(), any()) }
        assertThat(events).containsExactly(DebtUiEvent.DebtCreated(77L, "draft"))
    }

    @Test
    fun `conflicting restored draft warns without retry or false success`() = runTest {
        val viewModel = createViewModel()
        every { context.getString(R.string.debt_draft_already_saved) } returns "Check your debts"
        coEvery { createDebtUseCase(any(), "saved", false, "") } returns Result.failure(DebtDraftConflictException())
        val events = mutableListOf<DebtUiEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.events.collect { events += it }
        }
        viewModel.createDebt("Synthetic", null, DebtType.LEND, Money(100L), null, null, "", false, "saved")
        advanceUntilIdle()

        val error = viewModel.createSheetFeedback("saved").first()
        assertThat(error.message).isEqualTo("Check your debts")
        assertThat(error.onAction).isNull()
        assertThat(error.actionLabel).isNull()
        assertThat(events).isEmpty()
    }

    @Test
    fun `editing a failed draft invalidates retry and saves the new amount under the same id`() = runTest {
        val viewModel = createViewModel()
        coEvery { createDebtUseCase(any(), "draft", false, "") } returnsMany listOf(
            Result.failure(IllegalStateException("db error")),
            Result.success(77L),
        )

        fun submit(amount: Money) =
            viewModel.createDebt("Lan", null, DebtType.LEND, amount, null, null, "", false, "draft")

        val original = Money.fromMajorUnit(100L)
        val edited = Money.fromMajorUnit(200L)
        submit(original)
        advanceUntilIdle()
        val retry = checkNotNull(viewModel.createSheetFeedback("draft").first().onAction)

        assertThat(viewModel.editCreationDraft("draft")).isTrue()
        retry()
        advanceUntilIdle()
        coVerify(exactly = 1) { createDebtUseCase(any(), "draft", false, "") }

        submit(edited)
        advanceUntilIdle()
        coVerify(exactly = 1) { createDebtUseCase(match { it.originalAmount == edited }, "draft", false, "") }
        assertThat(viewModel.events.first()).isEqualTo(DebtUiEvent.DebtCreated(77L, "draft"))
    }

    @Test
    fun `deleteDebt failure emits error with retry action`() = runTest {
        val viewModel = createViewModel()
        coEvery { deleteDebtUseCase(9L) } returns Result.failure(RuntimeException("delete failed"))

        val feedbacks = mutableListOf<UiFeedback>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.feedback.collect { feedbacks += it }
        }

        viewModel.deleteDebt(9L)
        advanceUntilIdle()

        assertThat(feedbacks).hasSize(1)
        val feedback = feedbacks.single()
        assertThat(feedback.type).isEqualTo(FeedbackType.Error)
        assertThat(feedback.actionLabel).isEqualTo("Retry")
        assertThat(feedback.message).isEqualTo("Delete failed")

        coEvery { deleteDebtUseCase(9L) } returns Result.success(Unit)
        feedback.onAction?.invoke()
        advanceUntilIdle()

        assertThat(feedbacks).hasSize(2)
        assertThat(feedbacks.last().type).isEqualTo(FeedbackType.Success)
        assertThat(feedbacks.last().message).isEqualTo("Debt deleted")
    }

    @Test
    fun `toggleSettled exception emits error and rethrows CancellationException`() = runTest {
        val viewModel = createViewModel()
        coEvery { debtRepository.markSettled(5L, true) } throws IllegalStateException("disk full")

        val feedbacks = mutableListOf<UiFeedback>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.feedback.collect { feedbacks += it }
        }

        viewModel.toggleSettled(debtId = 5L, currentSettled = false)
        advanceUntilIdle()

        assertThat(feedbacks).hasSize(1)
        assertThat(feedbacks.single().type).isEqualTo(FeedbackType.Error)
        assertThat(feedbacks.single().actionLabel).isEqualTo("Retry")
        assertThat(feedbacks.single().message).isEqualTo("Settled update failed")

        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect {}
        }
        advanceUntilIdle()
        val cancellation = CancellationException("cancelled")
        val release = CompletableDeferred<Unit>()
        coEvery { debtRepository.markSettled(5L, true) } coAnswers {
            release.await()
            throw cancellation
        }

        val scopeJob = checkNotNull(viewModel.viewModelScope.coroutineContext[Job])
        val existingChildren = scopeJob.children.toSet()
        viewModel.toggleSettled(debtId = 5L, currentSettled = false)
        advanceUntilIdle()
        val operationJob = (scopeJob.children.toSet() - existingChildren).single()
        var completionCause: Throwable? = null
        operationJob.invokeOnCompletion { completionCause = it }
        assertThat(viewModel.uiState.value.isSubmitting).isTrue()

        release.complete(Unit)
        advanceUntilIdle()

        assertThat(operationJob.isCancelled).isTrue()
        assertThat(completionCause).isInstanceOf(CancellationException::class.java)
        assertThat(completionCause?.message).isEqualTo(cancellation.message)
        assertThat(viewModel.uiState.value.isSubmitting).isFalse()
        assertThat(feedbacks).hasSize(1)
        coVerify(exactly = 2) { debtRepository.markSettled(5L, true) }
    }

    @Test
    fun `createDebt ignores concurrent duplicate calls while in-flight and resets isSubmitting`() = runTest {
        val viewModel = createViewModel()
        val deferred = CompletableDeferred<Result<Long>>()
        coEvery { createDebtUseCase(any(), any(), any(), any()) } coAnswers { deferred.await() }

        val events = mutableListOf<DebtUiEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect {}
        }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.events.collect { events += it }
        }
        advanceUntilIdle()

        viewModel.createDebt(
            personName = "Minh",
            phoneNumber = null,
            type = DebtType.LEND,
            amount = Money(500_000_00L),
            walletId = null,
            dueDate = null,
            note = "Lunch",
            draftId = "draft",
            syncWithWallet = false,
        )
        viewModel.createDebt(
            personName = "Minh",
            phoneNumber = null,
            type = DebtType.LEND,
            amount = Money(500_000_00L),
            walletId = null,
            dueDate = null,
            note = "Lunch",
            draftId = "draft",
            syncWithWallet = false,
        )

        assertThat(viewModel.uiState.value.isSubmitting).isTrue()
        coVerify(exactly = 1) { createDebtUseCase(any(), any(), any(), any()) }

        deferred.complete(Result.success(101L))
        advanceUntilIdle()

        assertThat(viewModel.uiState.value.isSubmitting).isFalse()
        assertThat(events).containsExactly(DebtUiEvent.DebtCreated(101L, "draft"))
    }

    @Test
    fun `createDebt resets isSubmitting on failure so retry succeeds`() = runTest {
        val viewModel = createViewModel()
        val firstAttempt = CompletableDeferred<Result<Long>>()
        coEvery { createDebtUseCase(any(), any(), any(), any()) } coAnswers {
            firstAttempt.await()
        }

        val sheetFeedbacks = mutableListOf<UiFeedback>()
        val events = mutableListOf<DebtUiEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect {}
        }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.createSheetFeedback("A").collect { sheetFeedbacks += it }
        }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.events.collect { events += it }
        }
        advanceUntilIdle()

        viewModel.createDebt(
            personName = "Lan",
            phoneNumber = null,
            type = DebtType.BORROW,
            amount = Money(100_000_00L),
            walletId = null,
            dueDate = null,
            note = "",
            syncWithWallet = false,
            draftId = "A",
        )
        assertThat(viewModel.uiState.value.isSubmitting).isTrue()

        firstAttempt.complete(Result.failure(IllegalStateException("db error")))
        advanceUntilIdle()

        assertThat(viewModel.uiState.value.isSubmitting).isFalse()
        assertThat(sheetFeedbacks).hasSize(1)

        coEvery { createDebtUseCase(any(), any(), any(), any()) } returns Result.success(102L)
        val restored = viewModel.createSheetFeedback("A").first()
        restored.onAction?.invoke()
        advanceUntilIdle()

        assertThat(viewModel.uiState.value.isSubmitting).isFalse()
        assertThat(events).containsExactly(DebtUiEvent.DebtCreated(102L, "A"))
        assertThat(viewModel.acknowledgeDebtCreated(102L)).isTrue()
        restored.onAction?.invoke()
        advanceUntilIdle()
        coVerify(exactly = 2) { createDebtUseCase(any(), any(), any(), any()) }
    }

    @Test
    fun `dismissed creation cannot offer a late failure or retry an old save in another draft`() = runTest {
        val viewModel = createViewModel()
        val failure = CompletableDeferred<Result<Long>>()
        coEvery { createDebtUseCase(any(), any(), any(), any()) } coAnswers { failure.await() }
        val errors = mutableListOf<UiFeedback>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.createSheetFeedback("B").collect { errors += it }
        }
        fun submit(id: String) = viewModel.createDebt(
            personName = id,
            phoneNumber = null,
            type = DebtType.LEND,
            amount = Money(100L),
            walletId = null,
            dueDate = null,
            note = "",
            syncWithWallet = false,
            draftId = id,
        )
        submit("A")
        assertThat(viewModel.lockedCreationDraftId.value).isEqualTo("A")
        assertThat(viewModel.editCreationDraft("A")).isFalse()
        viewModel.dismissCreationDraft("A")
        assertThat(viewModel.editCreationDraft("B")).isTrue()
        failure.complete(Result.failure(IllegalStateException("db error")))
        advanceUntilIdle()
        assertThat(viewModel.lockedCreationDraftId.value).isNull()
        assertThat(errors).isEmpty()

        submit("B")
        advanceUntilIdle()
        val oldRetry = checkNotNull(errors.single().onAction)
        viewModel.dismissCreationDraft("B")
        oldRetry()
        advanceUntilIdle()
        coVerify(exactly = 2) { createDebtUseCase(any(), any(), any(), any()) }

        coEvery { createDebtUseCase(any(), any(), any(), any()) } returns Result.success(103L)
        submit("C")
        advanceUntilIdle()
        assertThat(viewModel.events.first()).isEqualTo(DebtUiEvent.DebtCreated(103L, "C"))
    }

    @Test
    fun `recordPayment and deleteDebt ignore concurrent calls and reset isSubmitting on failure`() = runTest {
        val viewModel = createViewModel()
        val debt = com.notepay.domain.model.Debt(
            id = 5L,
            personName = "Hoa",
            type = DebtType.LEND,
            originalAmount = Money(300_000_00L),
            createdAt = kotlin.time.Instant.parse("2026-10-01T00:00:00Z"),
        )
        val paymentDeferred = CompletableDeferred<Result<Long>>()
        coEvery { recordDebtPaymentUseCase(any(), any(), any(), any()) } coAnswers { paymentDeferred.await() }

        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect {}
        }
        advanceUntilIdle()

        viewModel.recordPayment(debt, Money(100_000_00L), null, "", false)
        viewModel.recordPayment(debt, Money(100_000_00L), null, "", false)

        assertThat(viewModel.uiState.value.isSubmitting).isTrue()
        coVerify(exactly = 1) { recordDebtPaymentUseCase(any(), any(), any(), any()) }

        paymentDeferred.complete(Result.failure(RuntimeException("payment fail")))
        advanceUntilIdle()
        assertThat(viewModel.uiState.value.isSubmitting).isFalse()

        val deleteDeferred = CompletableDeferred<Result<Unit>>()
        coEvery { deleteDebtUseCase(5L) } coAnswers { deleteDeferred.await() }

        viewModel.deleteDebt(5L)
        viewModel.deleteDebt(5L)

        assertThat(viewModel.uiState.value.isSubmitting).isTrue()
        coVerify(exactly = 1) { deleteDebtUseCase(5L) }

        deleteDeferred.complete(Result.failure(RuntimeException("delete fail")))
        advanceUntilIdle()
        assertThat(viewModel.uiState.value.isSubmitting).isFalse()
    }

    @Test
    fun `restoreSettled failure emits error with retry action and retries markSettled`() = runTest {
        val viewModel = createViewModel()
        coEvery { debtRepository.markSettled(5L, true) } returns Unit
        coEvery { debtRepository.markSettled(5L, false) } throws IllegalStateException("undo failed") andThen Unit

        val feedbacks = mutableListOf<UiFeedback>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.feedback.collect { feedbacks += it }
        }

        viewModel.toggleSettled(debtId = 5L, currentSettled = false)
        advanceUntilIdle()

        assertThat(feedbacks).hasSize(1)
        val undoFeedback = feedbacks.single()
        assertThat(undoFeedback.actionLabel).isEqualTo("Undo")

        undoFeedback.onAction?.invoke()
        advanceUntilIdle()

        assertThat(feedbacks).hasSize(2)
        val restoreError = feedbacks.last()
        assertThat(restoreError.type).isEqualTo(FeedbackType.Error)
        assertThat(restoreError.actionLabel).isEqualTo("Retry")
        assertThat(restoreError.message).isEqualTo("Settled update failed")

        restoreError.onAction?.invoke()
        advanceUntilIdle()

        coVerify(exactly = 2) { debtRepository.markSettled(5L, false) }
    }

    @Test
    fun `committed creation survives detached collector and blocks restored draft until acknowledged`() = runTest {
        val viewModel = createViewModel()
        val result = CompletableDeferred<Result<Long>>()
        coEvery { createDebtUseCase(any(), any(), any(), any()) } coAnswers { result.await() }
        val seen = mutableListOf<DebtUiEvent>()
        val observer = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.events.collect { seen += it }
        }
        fun submitDraft(id: String = "restored") = viewModel.createDebt(
            personName = "Synthetic debtor",
            phoneNumber = null,
            type = DebtType.LEND,
            amount = Money(50_000L),
            walletId = null,
            dueDate = null,
            note = "Synthetic draft",
            draftId = id,
            syncWithWallet = false,
        )

        submitDraft()
        observer.cancelAndJoin()
        result.complete(Result.success(301L))
        advanceUntilIdle()
        assertThat(seen).isEmpty()

        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.events.collect { seen += it }
        }
        advanceUntilIdle()
        assertThat(seen).containsExactly(DebtUiEvent.DebtCreated(301L, "restored"))
        assertThat(viewModel.lockedCreationDraftId.value).isEqualTo("restored")
        assertThat(viewModel.editCreationDraft("restored")).isFalse()

        submitDraft()
        coVerify(exactly = 1) { createDebtUseCase(any(), any(), any(), any()) }
        assertThat(viewModel.acknowledgeDebtCreated(999L)).isFalse()
        assertThat(viewModel.acknowledgeDebtCreated(301L)).isTrue()
        assertThat(viewModel.lockedCreationDraftId.value).isNull()
        assertThat(viewModel.acknowledgeDebtCreated(301L)).isFalse()

        val reattached = mutableListOf<DebtUiEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.events.collect { reattached += it }
        }
        advanceUntilIdle()
        assertThat(reattached).isEmpty()

        coEvery { createDebtUseCase(any(), any(), any(), any()) } returns Result.success(302L)
        submitDraft("new")
        advanceUntilIdle()
        assertThat(reattached).containsExactly(DebtUiEvent.DebtCreated(302L, "new"))
        assertThat(viewModel.acknowledgeDebtCreated(301L)).isFalse()
        assertThat(viewModel.acknowledgeDebtCreated(302L)).isTrue()
        coVerify(exactly = 2) { createDebtUseCase(any(), any(), any(), any()) }
    }
}
