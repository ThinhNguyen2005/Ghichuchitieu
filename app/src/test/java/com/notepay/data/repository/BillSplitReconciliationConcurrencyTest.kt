package com.notepay.data.repository

import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.notepay.MainDispatcherRule
import com.notepay.R
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.LedgerAuthority
import com.notepay.data.local.entity.BillSplitEntity
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import com.notepay.data.mapper.BillSplitMapper
import com.notepay.data.remote.VietQrBankRepository
import com.notepay.domain.model.BillSplitSettlementResult
import com.notepay.domain.model.Category
import com.notepay.domain.model.TransactionType
import com.notepay.domain.repository.TransactionRepository
import com.notepay.domain.repository.WalletRepository
import com.notepay.domain.usecase.AddTransactionUseCase
import com.notepay.domain.usecase.billsplit.SettleBillSplitsUseCase
import com.notepay.feature.billsplit.main.BillSplitViewModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.time.Instant
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class BillSplitReconciliationConcurrencyTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private lateinit var database: NotePayDatabase
    private lateinit var authority: LedgerAuthority
    private lateinit var repository: BillSplitRepositoryImpl
    private lateinit var settle: SettleBillSplitsUseCase

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), NotePayDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(NotePayDatabase.LEDGER_CONTROL_CREATE_CALLBACK)
            .build()
        authority = LedgerAuthority(database, Dispatchers.IO)
        runBlocking { authority.open(authority.beginBoundary()) }
        repository = BillSplitRepositoryImpl(com.notepay.data.local.ScopedBillSplitAccess(database,authority), BillSplitMapper(), database, Dispatchers.IO, authority)
        settle = SettleBillSplitsUseCase(repository)
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun concurrentReconciliationSameIncomeSettlesExactlyOneGroupAndPreservesLedger() = runTest {
        val fixture = seed()
        val groups = listOf(listOf(1L, 2L, 1L), listOf(3L, 4L, 3L))
        val times = listOf(30_000L, 40_000L)
        val entered = Channel<Unit>(capacity = 2)
        val start = CompletableDeferred<Unit>()
        val attempts = groups.mapIndexed { index, group ->
            async(Dispatchers.IO) {
                entered.send(Unit)
                start.await()
                settle.settleWithReconciliation(
                    group,
                    fixture.incomeId,
                    Instant.fromEpochMilliseconds(times[index]),
                ).getOrThrow()
            }
        }
        // Both independent callers are waiting at the same gate, rather than
        // running the second request after inspecting the first result.
        repeat(2) { entered.receive() }
        start.complete(Unit)

        val results = attempts.awaitAll()
        val success = BillSplitSettlementResult.Settled(2, true)
        assertThat(results).containsExactly(success, BillSplitSettlementResult.IncomeAlreadyUsed)

        val winner = results.indexOf(success)
        val stored = database.billSplitDao().getAll().associateBy { it.id }
        assertThat(stored.keys).containsExactly(1L, 2L, 3L, 4L)
        for (id in groups[winner].distinct()) {
            val split = stored.getValue(id)
            assertThat(split.isPaid).isTrue()
            assertThat(split.reconciliationTxId).isEqualTo(fixture.incomeId)
            assertThat(split.paidAt).isEqualTo(times[winner])
        }
        for (id in groups[1 - winner].distinct()) {
            assertThat(stored.getValue(id).isPaid).isFalse()
            assertThat(stored.getValue(id).reconciliationTxId).isNull()
            assertThat(stored.getValue(id).paidAt).isNull()
        }
        assertThat(database.billSplitDao().countByReconciliationTxId(fixture.incomeId)).isEqualTo(2)
        assertLedgerUnchanged(fixture)
    }

    @Test
    fun emptyInvalidAndPartialReconciliationNeverMutatesLedgerOrRemainingSplits() = runTest {
        val fixture = seed()
        val dao = database.billSplitDao()
        assertThat(dao.markAsPaid(id = 1L, paidAt = 5_000L)).isEqualTo(1)
        val original = dao.getAll().sortedBy { it.id }
        val paidAt = Instant.fromEpochMilliseconds(30_000L)

        assertThat(settle.settleWithReconciliation(emptyList(), fixture.incomeId, paidAt).getOrThrow())
            .isEqualTo(BillSplitSettlementResult.NothingSettled)
        for (invalidIncomeId in listOf(fixture.expenseId, Long.MAX_VALUE)) {
            assertThat(settle.settleWithReconciliation(listOf(3L, 4L, 3L), invalidIncomeId, paidAt).getOrThrow())
                .isEqualTo(BillSplitSettlementResult.InvalidIncomeTransaction)
        }
        assertThat(settle.settleWithReconciliation(listOf(1L, 2L, 2L), fixture.incomeId, paidAt).getOrThrow())
            .isEqualTo(BillSplitSettlementResult.PartialConflict)

        assertThat(dao.getAll().sortedBy { it.id }).containsExactlyElementsIn(original).inOrder()
        assertThat(dao.countByReconciliationTxId(fixture.incomeId)).isEqualTo(0)
        assertLedgerUnchanged(fixture)
    }

    @Test
    fun lateSettlementWriteFailureRollsBackEarlierLinkAndRetrySucceeds() = runTest {
        val fixture = seed()
        val dao = database.billSplitDao()
        val original = dao.getAll().sortedBy { it.id }
        val paidAt = Instant.fromEpochMilliseconds(30_000L)
        val sqlite = database.openHelper.writableDatabase
        sqlite.execSQL(
            """
            CREATE TRIGGER fail_reconciliation_second_split BEFORE UPDATE ON bill_splits
            WHEN NEW.id = 2 AND NEW.reconciliation_tx_id IS NOT NULL
            BEGIN SELECT RAISE(ABORT, 'forced reconciliation failure'); END
            """.trimIndent(),
        )
        try {
            val failed = settle.settleWithReconciliation(listOf(1L, 2L), fixture.incomeId, paidAt)
            assertThat(failed.isFailure).isTrue()
            assertThat(checkNotNull(failed.exceptionOrNull()).message).contains("forced reconciliation failure")
            assertThat(dao.getAll().sortedBy { it.id }).containsExactlyElementsIn(original).inOrder()
            assertThat(dao.countByReconciliationTxId(fixture.incomeId)).isEqualTo(0)
            assertLedgerUnchanged(fixture)
        } finally {
            sqlite.execSQL("DROP TRIGGER fail_reconciliation_second_split")
        }

        assertThat(settle.settleWithReconciliation(listOf(1L, 2L), fixture.incomeId, paidAt).getOrThrow())
            .isEqualTo(BillSplitSettlementResult.Settled(2, true))
        assertThat(dao.countByReconciliationTxId(fixture.incomeId)).isEqualTo(2)
        assertLedgerUnchanged(fixture)
    }

    @Test
    fun viewModelFeedbackUsesActualRoomSettlementAndRejectsReusedIncome() = runTest {
        val fixture = seed()
        val context = mockk<Context> {
            every { getString(R.string.feedback_bill_split_reconciled) } returns "reconciled"
            every { getString(R.string.feedback_bill_split_reconcile_tx_used) } returns "income_used"
        }
        val transactionRepository = mockk<TransactionRepository> {
            every { observeAll() } returns emptyFlow()
        }
        val walletRepository = mockk<WalletRepository> {
            every { observeAll() } returns emptyFlow()
        }
        val addTransaction = mockk<AddTransactionUseCase>()
        val banks = mockk<VietQrBankRepository> {
            coEvery { getBanks() } returns emptyList()
        }
        val viewModel = BillSplitViewModel(
            appContext = context,
            billSplitRepository = repository,
            transactionRepository = transactionRepository,
            walletRepository = walletRepository,
            addTransaction = addTransaction,
            settleBillSplitsUseCase = settle,
            vietQrBankRepository = banks,
            ledgerAuthority = authority,
        )

        val settlements = Channel<UiFeedback>(Channel.UNLIMITED)
        val errors = Channel<UiFeedback>(Channel.UNLIMITED)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.settledFeedback.collect { settlements.send(it) }
        }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.feedback.collect { errors.send(it) }
        }

        try {
            viewModel.markDebtorAsPaidWithReconciliation("An", listOf(1L, 2L, 1L), fixture.incomeId)
            val success = withContext(Dispatchers.IO) {
                withTimeout(10_000L) { settlements.receive() }
            }
            assertThat(success).isEqualTo(UiFeedback("reconciled", type = FeedbackType.Success))

            viewModel.markDebtorAsPaidWithReconciliation("An", listOf(3L, 4L), fixture.incomeId)
            val rejected = withContext(Dispatchers.IO) {
                withTimeout(10_000L) { errors.receive() }
            }
            assertThat(rejected).isEqualTo(UiFeedback("income_used", type = FeedbackType.Error))
            advanceUntilIdle()
            assertThat(settlements.tryReceive().isFailure).isTrue()
            assertThat(errors.tryReceive().isFailure).isTrue()
            assertThat(database.billSplitDao().countByReconciliationTxId(fixture.incomeId)).isEqualTo(2)
            assertThat(database.billSplitDao().getById(3L)?.isPaid).isFalse()
            assertThat(database.billSplitDao().getById(4L)?.isPaid).isFalse()
            assertLedgerUnchanged(fixture)
            coVerify(exactly = 0) { addTransaction(any()) }
        } finally {
            viewModel.viewModelScope.cancel()
        }
    }

    private suspend fun seed(): Fixture {
        database.walletDao().upsert(
            WalletEntity(1L, "Test wallet", 0L, "wallet", "primary", createdAt = 1_000L, scopeKey = "LOCAL"),
        )
        val expenseId = database.transactionDao().upsert(
            TransactionEntity(
                scopeKey = "LOCAL",
                amountCents = 200_000_00L,
                type = TransactionType.EXPENSE.name,
                category = Category.FOOD.name,
                note = "Synthetic expense",
                occurredAt = 1_000L,
                walletId = 1L,
                createdAt = 1_000L,
            ),
        )
        val incomeId = database.transactionDao().upsert(
            TransactionEntity(
                scopeKey = "LOCAL",
                amountCents = 100_000_00L,
                type = TransactionType.INCOME.name,
                category = Category.OTHER.name,
                note = "Synthetic repayment",
                occurredAt = 2_000L,
                walletId = 1L,
                createdAt = 2_000L,
            ),
        )
        database.billSplitDao().upsertAll(
            (1L..4L).map { id ->
                BillSplitEntity(
                    scopeKey = "LOCAL",
                    id = id,
                    transactionId = expenseId,
                    debtorName = "An",
                    amountCents = 50_000_00L,
                    memoCode = "NP-SYNTH-$id",
                    createdAt = 1_000L,
                )
            },
        )
        // The scoped reader, not merely raw DAO, must see the exact fixture graph.
        val scoped = database.scopedLedgerDao()
        assertThat(scoped.getWallet(null, 1L)?.scopeKey).isEqualTo("LOCAL")
        assertThat(scoped.getTransaction(null, incomeId)?.walletId).isEqualTo(1L)
        assertThat(scoped.getTransaction(null, expenseId)?.walletId).isEqualTo(1L)
        return Fixture(expenseId, incomeId, database.transactionDao().getAll().sortedBy { it.id })
    }

    private suspend fun assertLedgerUnchanged(fixture: Fixture) {
        assertThat(database.transactionDao().getAll().sortedBy { it.id })
            .containsExactlyElementsIn(fixture.ledger).inOrder()
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
        val receiptCount = database.openHelper.readableDatabase
            .query("SELECT COUNT(*) FROM bill_split_create_receipts")
            .use { cursor ->
                check(cursor.moveToFirst())
                cursor.getInt(0)
            }
        assertThat(receiptCount).isEqualTo(0)
    }

    private data class Fixture(
        val expenseId: Long,
        val incomeId: Long,
        val ledger: List<TransactionEntity>,
    )
}
