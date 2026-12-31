package com.notepay.feature.billsplit.main

import android.content.Context
import com.google.common.truth.Truth.assertThat
import com.notepay.MainDispatcherRule
import com.notepay.R
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.data.remote.VietQrBankRepository
import com.notepay.domain.model.BillSplitSettlementResult
import com.notepay.domain.repository.BillSplitRepository
import com.notepay.domain.repository.TransactionRepository
import com.notepay.domain.repository.WalletRepository
import com.notepay.domain.usecase.AddTransactionUseCase
import com.notepay.domain.usecase.billsplit.SettleBillSplitsUseCase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BillSplitViewModelSettlementTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private lateinit var context: Context
    private lateinit var billSplitRepository: BillSplitRepository
    private lateinit var transactionRepository: TransactionRepository
    private lateinit var walletRepository: WalletRepository
    private lateinit var addTransaction: AddTransactionUseCase
    private lateinit var settleBillSplitsUseCase: SettleBillSplitsUseCase
    private lateinit var bankRepository: VietQrBankRepository
    private lateinit var viewModel: BillSplitViewModel

    @Before
    fun setUp() {
        context = mockk {
            every { getString(R.string.feedback_bill_split_nothing_settled) } returns "nothing_settled"
            every {
                getString(R.string.feedback_bill_split_partial_settled, any<Int>(), any<Int>())
            } answers {
                val args = secondArg<Array<Any>>()
                "partial_${args[0]}_of_${args[1]}"
            }
            every { getString(R.string.feedback_bill_split_reconcile_invalid_tx) } returns "invalid_tx"
            every { getString(R.string.feedback_bill_split_reconcile_tx_used) } returns "tx_used"
            every { getString(R.string.feedback_bill_split_reconcile_shared_unsupported) } returns "shared_unsupported"
            every {
                getString(R.string.feedback_bill_split_reconcile_amount_mismatch, any<String>(), any<String>())
            } returns "amount_mismatch"
            every { getString(R.string.feedback_bill_split_reconcile_partial_conflict) } returns "partial_conflict"
            every { getString(R.string.feedback_bill_split_mark_failed) } returns "mark_failed"
            every { getString(R.string.feedback_bill_split_marked_paid) } returns "marked_paid"
            every { getString(R.string.feedback_bill_split_reconciled) } returns "reconciled"
        }
        billSplitRepository = mockk(relaxed = true) {
            every { observeUnpaid() } returns emptyFlow()
            every { observePaid() } returns emptyFlow()
        }
        transactionRepository = mockk(relaxed = true) {
            every { observeAll() } returns emptyFlow()
        }
        walletRepository = mockk(relaxed = true) {
            every { observeAll() } returns emptyFlow()
        }
        addTransaction = mockk(relaxed = true)
        settleBillSplitsUseCase = mockk()
        bankRepository = mockk {
            coEvery { getBanks() } returns emptyList()
        }
        viewModel = BillSplitViewModel(
            appContext = context,
            billSplitRepository = billSplitRepository,
            transactionRepository = transactionRepository,
            walletRepository = walletRepository,
            addTransaction = addTransaction,
            settleBillSplitsUseCase = settleBillSplitsUseCase,
            vietQrBankRepository = bankRepository,
        )
    }

    @Test
    fun `empty split list emits Info and skips use case`() = runTest {
        val feedback = mutableListOf<UiFeedback>()
        val settled = mutableListOf<UiFeedback>()
        val j1 = launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.feedback.collect { feedback += it } }
        val j2 = launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.settledFeedback.collect { settled += it } }

        viewModel.markDebtorAsPaidWithReconciliation("An", emptyList(), null)
        advanceUntilIdle()

        assertThat(feedback).containsExactly(UiFeedback("nothing_settled", type = FeedbackType.Info))
        assertThat(settled).isEmpty()
        coVerify(exactly = 0) { settleBillSplitsUseCase.settleWithReconciliation(any(), any(), any()) }
        coVerify(exactly = 0) { addTransaction(any()) }
        j1.cancel()
        j2.cancel()
    }

    @Test
    fun `reconciled settlement emits Success without creating duplicate income`() = runTest {
        coEvery {
            settleBillSplitsUseCase.settleWithReconciliation(listOf(1L, 2L), 99L, any())
        } returns Result.success(BillSplitSettlementResult.Settled(updatedCount = 2, reconciled = true))
        val settled = mutableListOf<UiFeedback>()
        val j = launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.settledFeedback.collect { settled += it } }

        viewModel.markDebtorAsPaidWithReconciliation("An", listOf(1L, 2L, 1L), 99L)
        advanceUntilIdle()

        assertThat(settled).containsExactly(UiFeedback("reconciled", type = FeedbackType.Success))
        coVerify(exactly = 0) { addTransaction(any()) }
        j.cancel()
    }

    @Test
    fun `partial manual settlement emits Warning instead of settled Success`() = runTest {
        coEvery {
            settleBillSplitsUseCase.settleWithReconciliation(listOf(1L, 2L), null, any())
        } returns Result.success(BillSplitSettlementResult.Partial(updatedCount = 1, requestedCount = 2))
        val feedback = mutableListOf<UiFeedback>()
        val settled = mutableListOf<UiFeedback>()
        val j1 = launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.feedback.collect { feedback += it } }
        val j2 = launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.settledFeedback.collect { settled += it } }

        viewModel.markDebtorAsPaid("An", listOf(1L, 2L))
        advanceUntilIdle()

        assertThat(feedback).containsExactly(UiFeedback("partial_1_of_2", type = FeedbackType.Warning))
        assertThat(settled).isEmpty()
        j1.cancel()
        j2.cancel()
    }

    @Test
    fun `reconciliation rejections emit exact error or warning and never emit settled Success`() = runTest {
        val scenarios = listOf(
            BillSplitSettlementResult.NothingSettled to UiFeedback("nothing_settled", type = FeedbackType.Info),
            BillSplitSettlementResult.InvalidIncomeTransaction to UiFeedback("invalid_tx", type = FeedbackType.Error),
            BillSplitSettlementResult.IncomeAlreadyUsed to UiFeedback("tx_used", type = FeedbackType.Error),
            BillSplitSettlementResult.SharedWalletUnsupported to UiFeedback("shared_unsupported", type = FeedbackType.Error),
            BillSplitSettlementResult.AmountMismatch(100_000_00L, 50_000_00L) to
                UiFeedback("amount_mismatch", type = FeedbackType.Error),
            BillSplitSettlementResult.PartialConflict to UiFeedback("partial_conflict", type = FeedbackType.Warning),
        )
        val feedback = mutableListOf<UiFeedback>()
        val settled = mutableListOf<UiFeedback>()
        val j1 = launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.feedback.collect { feedback += it } }
        val j2 = launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.settledFeedback.collect { settled += it } }

        scenarios.forEachIndexed { idx, (outcome, _) ->
            val txId = (idx + 1).toLong()
            coEvery {
                settleBillSplitsUseCase.settleWithReconciliation(listOf(5L), txId, any())
            } returns Result.success(outcome)
            viewModel.markDebtorAsPaidWithReconciliation("An", listOf(5L), txId)
        }
        advanceUntilIdle()

        assertThat(feedback).containsExactlyElementsIn(scenarios.map { it.second }).inOrder()
        assertThat(settled).isEmpty()
        j1.cancel()
        j2.cancel()
    }

    @Test
    fun `settlement failure emits Error on feedback and never emits settled success`() = runTest {
        coEvery {
            settleBillSplitsUseCase.settleWithReconciliation(listOf(3L), null, any())
        } returns Result.failure(IllegalStateException("boom"))
        val feedback = mutableListOf<UiFeedback>()
        val settled = mutableListOf<UiFeedback>()
        val j1 = launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.feedback.collect { feedback += it } }
        val j2 = launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.settledFeedback.collect { settled += it } }

        viewModel.markDebtorAsPaid("An", listOf(3L))
        advanceUntilIdle()

        assertThat(feedback).containsExactly(UiFeedback("mark_failed", type = FeedbackType.Error))
        assertThat(settled).isEmpty()
        j1.cancel()
        j2.cancel()
    }
}
