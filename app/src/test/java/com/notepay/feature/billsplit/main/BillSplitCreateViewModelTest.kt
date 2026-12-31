package com.notepay.feature.billsplit.main

import com.google.common.truth.Truth.assertThat
import com.notepay.domain.repository.BillSplitRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BillSplitCreateViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val repository = mockk<BillSplitRepository> {
        every { observePaid() } returns flowOf(emptyList())
        every { observeUnpaid() } returns flowOf(emptyList())
    }
    private val draftId = "draft"
    private val epoch = "fixture-epoch"
    private val transactionId = 42L
    private val amounts = listOf("An" to 1_000_000L)

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun submissionFailureAllowsExactRetryButDoubleTapDoesNotWriteAgain() = runTest(dispatcher) {
        val completion = CompletableDeferred<Boolean>()
        coEvery { repository.createOnce(draftId, epoch, transactionId, amounts) } coAnswers { completion.await() }
        val viewModel = viewModel()

        viewModel.createBillSplits(draftId, epoch, transactionId, amounts)
        viewModel.createBillSplits(draftId, epoch, transactionId, amounts)
        runCurrent()
        assertThat(viewModel.createSubmission.value?.status).isEqualTo(BillSplitCreateStatus.Saving)
        coVerify(exactly = 1) { repository.createOnce(draftId, epoch, transactionId, amounts) }

        completion.completeExceptionally(IllegalStateException("synthetic write failure"))
        advanceUntilIdle()
        assertThat(viewModel.createSubmission.value).isEqualTo(
            BillSplitCreateSubmission(draftId, epoch, BillSplitCreateStatus.Failed),
        )

        coEvery { repository.createOnce(draftId, epoch, transactionId, amounts) } returns true
        viewModel.createBillSplits(draftId, epoch, transactionId, amounts)
        advanceUntilIdle()
        viewModel.createBillSplits(draftId, epoch, transactionId, amounts)
        advanceUntilIdle()

        assertThat(viewModel.createSubmission.value?.status).isEqualTo(BillSplitCreateStatus.Saved)
        coVerify(exactly = 2) { repository.createOnce(draftId, epoch, transactionId, amounts) }
    }

    @Test
    fun conflictingReplayIsNotReportedAsNewSave() = runTest(dispatcher) {
        coEvery { repository.createOnce(draftId, epoch, transactionId, amounts) } returns false
        val viewModel = viewModel()
        viewModel.createBillSplits(draftId, epoch, transactionId, amounts)
        advanceUntilIdle()

        assertThat(viewModel.createSubmission.value).isEqualTo(
            BillSplitCreateSubmission(draftId, epoch, BillSplitCreateStatus.ChangedAfterSave),
        )
    }

    @Test
    fun staleEpochIsNotReportedAsSuccessOrAutomaticallyRebound() = runTest(dispatcher) {
        coEvery { repository.createOnce(draftId, epoch, transactionId, amounts) } throws
            com.notepay.domain.model.StaleLedgerDraftException()
        val model = viewModel()
        model.createBillSplits(draftId, epoch, transactionId, amounts)
        advanceUntilIdle()
        assertThat(model.createSubmission.value).isEqualTo(
            BillSplitCreateSubmission(draftId, epoch, BillSplitCreateStatus.StaleDraft),
        )
        coVerify(exactly = 1) { repository.createOnce(draftId, epoch, transactionId, amounts) }
    }

    private fun viewModel() = BillSplitViewModel(
        appContext = mockk(),
        billSplitRepository = repository,
        transactionRepository = mockk { every { observeAll() } returns flowOf(emptyList()) },
        walletRepository = mockk { every { observeAll() } returns flowOf(emptyList()) },
        addTransaction = mockk(),
        settleBillSplitsUseCase = mockk(),
        vietQrBankRepository = mockk { coEvery { getBanks() } returns emptyList() },
    )
}
