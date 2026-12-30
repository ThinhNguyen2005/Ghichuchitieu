package com.notepay.feature.billsplit.main

import android.content.Context
import com.google.common.truth.Truth.assertThat
import com.notepay.MainDispatcherRule
import com.notepay.R
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.data.remote.VietQrBankRepository
import com.notepay.domain.model.Category
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.money.Money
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
import kotlin.time.Instant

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
            every { getString(R.string.feedback_bill_split_reconcile_invalid_tx) } returns "invalid_tx"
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
    fun `empty split list emits Info and skips settlement`() = runTest {
        val feedback = mutableListOf<UiFeedback>()
        val settled = mutableListOf<UiFeedback>()
        val j1 = launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.feedback.collect { feedback += it } }
        val j2 = launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.settledFeedback.collect { settled += it } }

        viewModel.markDebtorAsPaidWithReconciliation("An", emptyList(), null)
        advanceUntilIdle()

        assertThat(feedback).containsExactly(UiFeedback("nothing_settled", type = FeedbackType.Info))
        assertThat(settled).isEmpty()
        coVerify(exactly = 0) { settleBillSplitsUseCase(any(), any()) }
        coVerify(exactly = 0) { addTransaction(any()) }
        j1.cancel()
        j2.cancel()
    }

    @Test
    fun `zero updated rows emits Info on feedback and does not emit settled success`() = runTest {
        coEvery { settleBillSplitsUseCase(listOf(10L, 20L), any()) } returns Result.success(0)
        val feedback = mutableListOf<UiFeedback>()
        val settled = mutableListOf<UiFeedback>()
        val j1 = launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.feedback.collect { feedback += it } }
        val j2 = launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.settledFeedback.collect { settled += it } }

        viewModel.markDebtorAsPaidWithReconciliation("An", listOf(10L, 10L, 20L), null)
        advanceUntilIdle()

        assertThat(feedback).containsExactly(UiFeedback("nothing_settled", type = FeedbackType.Info))
        assertThat(settled).isEmpty()
        coVerify(exactly = 1) { settleBillSplitsUseCase(listOf(10L, 20L), any()) }
        j1.cancel()
        j2.cancel()
    }

    @Test
    fun `valid income transaction reports reconciled success without creating duplicate income`() = runTest {
        val incomeTx = sampleTx(id = 99L, type = TransactionType.INCOME)
        coEvery { transactionRepository.getById(99L) } returns incomeTx
        coEvery { settleBillSplitsUseCase(listOf(1L, 2L), any()) } returns Result.success(2)
        val settled = mutableListOf<UiFeedback>()
        val j = launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.settledFeedback.collect { settled += it } }

        viewModel.markDebtorAsPaidWithReconciliation("An", listOf(1L, 2L, 1L), 99L)
        advanceUntilIdle()

        assertThat(settled).containsExactly(UiFeedback("reconciled", type = FeedbackType.Success))
        coVerify(exactly = 0) { addTransaction(any()) }
        j.cancel()
    }

    @Test
    fun `invalid reconciliation income transaction blocks settlement and emits Error`() = runTest {
        val cases = listOf<Transaction?>(
            null,
            sampleTx(id = 10L, type = TransactionType.EXPENSE),
            sampleTx(id = 11L, type = TransactionType.INCOME, isInternalTransfer = true),
            sampleTx(id = 12L, type = TransactionType.INCOME, deletedAtEpochMs = 1_700_000_000_000L),
        )
        val feedback = mutableListOf<UiFeedback>()
        val settled = mutableListOf<UiFeedback>()
        val j1 = launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.feedback.collect { feedback += it } }
        val j2 = launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.settledFeedback.collect { settled += it } }

        cases.forEachIndexed { idx, tx ->
            val txId = (idx + 1).toLong()
            coEvery { transactionRepository.getById(txId) } returns tx
            viewModel.markDebtorAsPaidWithReconciliation("An", listOf(5L), txId)
        }
        advanceUntilIdle()

        assertThat(feedback).hasSize(cases.size)
        feedback.forEach { assertThat(it).isEqualTo(UiFeedback("invalid_tx", type = FeedbackType.Error)) }
        assertThat(settled).isEmpty()
        coVerify(exactly = 0) { settleBillSplitsUseCase(any(), any()) }
        j1.cancel()
        j2.cancel()
    }

    @Test
    fun `concurrent requests produce one success and one Info when second updates zero rows`() = runTest {
        coEvery { settleBillSplitsUseCase(listOf(7L, 8L), any()) } returnsMany listOf(
            Result.success(2),
            Result.success(0),
        )
        val feedback = mutableListOf<UiFeedback>()
        val settled = mutableListOf<UiFeedback>()
        val j1 = launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.feedback.collect { feedback += it } }
        val j2 = launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.settledFeedback.collect { settled += it } }

        viewModel.markDebtorAsPaid("An", listOf(7L, 8L))
        viewModel.markDebtorAsPaid("An", listOf(7L, 8L))
        advanceUntilIdle()

        assertThat(settled).containsExactly(UiFeedback("marked_paid", type = FeedbackType.Success))
        assertThat(feedback).containsExactly(UiFeedback("nothing_settled", type = FeedbackType.Info))
        j1.cancel()
        j2.cancel()
    }

    @Test
    fun `settlement failure emits Error on feedback and never emits settled success`() = runTest {
        coEvery { settleBillSplitsUseCase(listOf(3L), any()) } returns
            Result.failure(IllegalStateException("boom"))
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

    private fun sampleTx(
        id: Long,
        type: TransactionType,
        isInternalTransfer: Boolean = false,
        deletedAtEpochMs: Long? = null,
    ) = Transaction(
        id = id,
        amount = Money(50_000_00),
        type = type,
        category = Category.OTHER,
        note = "test",
        occurredAt = Instant.fromEpochMilliseconds(1_700_000_000_000L),
        walletId = 1L,
        isInternalTransfer = isInternalTransfer,
        deletedAtEpochMs = deletedAtEpochMs,
    )
}
