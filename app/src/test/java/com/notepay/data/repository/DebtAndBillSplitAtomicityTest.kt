package com.notepay.data.repository

import android.database.sqlite.SQLiteConstraintException
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.notepay.core.platform.widget.WidgetUpdateHelper
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.entity.BillSplitEntity
import com.notepay.data.local.entity.SyncOutboxEntity
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import com.notepay.data.mapper.BillSplitMapper
import com.notepay.data.mapper.DebtMapper
import com.notepay.data.mapper.TransactionMapper
import com.notepay.data.mapper.WalletMapper
import com.notepay.domain.model.ReconciledTransactionException
import com.notepay.domain.model.Category
import com.notepay.domain.model.Debt
import com.notepay.domain.model.DebtDraftConflictException
import com.notepay.domain.model.DebtPayment
import com.notepay.domain.model.DebtType
import com.notepay.domain.model.SharedWalletRole
import com.notepay.domain.model.SyncStatus
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.model.Wallet
import com.notepay.domain.money.Money
import com.notepay.domain.repository.WalletReferencedByDebtException
import com.notepay.domain.shared.SharedTransactionSyncPort
import com.notepay.domain.shared.SharedWalletPermissionDeniedException
import com.notepay.domain.shared.SharedWalletPermissionGuard
import com.notepay.domain.usecase.DeleteTransactionUseCase
import com.notepay.domain.usecase.AddTransactionUseCase
import com.notepay.domain.usecase.billsplit.SettleBillSplitsUseCase
import com.notepay.domain.usecase.debt.CreateDebtUseCase
import com.notepay.domain.usecase.debt.DeleteDebtUseCase
import com.notepay.domain.usecase.debt.GetDebtSummaryUseCase
import com.notepay.domain.usecase.debt.GetDebtsUseCase
import com.notepay.domain.usecase.debt.RecordDebtPaymentUseCase
import com.notepay.feature.debt.management.DebtUiEvent
import com.notepay.feature.debt.management.DebtViewModel
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertFailsWith
import kotlin.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class DebtAndBillSplitAtomicityTest {

    private lateinit var database: NotePayDatabase
    private lateinit var syncPort: FakeInTransactionSyncPort
    private lateinit var debtRepository: DebtRepositoryImpl
    private lateinit var billSplitRepository: BillSplitRepositoryImpl
    private lateinit var deleteTransactionUseCase: DeleteTransactionUseCase
    private lateinit var walletRepository: WalletRepositoryImpl
    private lateinit var addTransactionUseCase: AddTransactionUseCase
    private lateinit var createDebtUseCase: CreateDebtUseCase
    private lateinit var recordDebtPaymentUseCase: RecordDebtPaymentUseCase
    private lateinit var settleBillSplitsUseCase: SettleBillSplitsUseCase

    @Before
    fun setUp() = openDatabase()

    private fun openDatabase(file: String? = null) {
        val context = RuntimeEnvironment.getApplication()
        val builder = if (file == null) {
            Room.inMemoryDatabaseBuilder(context, NotePayDatabase::class.java)
        } else {
            Room.databaseBuilder(context, NotePayDatabase::class.java, file)
        }
        database = builder.allowMainThreadQueries().build()
        syncPort = FakeInTransactionSyncPort(database, TransactionMapper())
        val transactionRepository = TransactionRepositoryImpl(
            dao = database.transactionDao(),
            mapper = TransactionMapper(),
            database = database,
            categoryRepository = CategoryRepositoryImpl(context),
            context = context,
            dispatcher = Dispatchers.IO,
        )
        walletRepository = WalletRepositoryImpl(
            dao = database.walletDao(),
            transactionDao = database.transactionDao(),
            database = database,
            mapper = WalletMapper(),
            dispatcher = Dispatchers.IO,
        )
        deleteTransactionUseCase = DeleteTransactionUseCase(transactionRepository, Dispatchers.IO)
        addTransactionUseCase = AddTransactionUseCase(
            transactionRepo = transactionRepository,
            walletRepo = walletRepository,
            dispatcher = Dispatchers.IO,
            sharedWalletCoordinator = syncPort,
        )
        debtRepository = DebtRepositoryImpl(
            database = database,
            mapper = DebtMapper(),
            walletMapper = WalletMapper(),
            sharedTransactionSyncPort = syncPort,
            context = context,
            ioDispatcher = Dispatchers.IO,
        )
        billSplitRepository = BillSplitRepositoryImpl(
            dao = database.billSplitDao(),
            mapper = BillSplitMapper(),
            database = database,
            dispatcher = Dispatchers.IO,
        )
        createDebtUseCase = CreateDebtUseCase(debtRepository, addTransactionUseCase, Dispatchers.IO)
        recordDebtPaymentUseCase = RecordDebtPaymentUseCase(debtRepository, addTransactionUseCase, Dispatchers.IO)
        settleBillSplitsUseCase = SettleBillSplitsUseCase(billSplitRepository)
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun createDebtAtomically_commitsDebtAndSharedTransactionThenSchedulesSync() = runTest {
        seedWallet(id = 2L, isShared = true, remoteId = "remote-w-2", role = SharedWalletRole.OWNER)

        val result = createDebtUseCase(
            debt = sampleDebt(walletId = 2L),
            draftId = "draft",
            syncWithWallet = true,
            transactionNote = "Cho vay Lan",
        )

        assertThat(result.isSuccess).isTrue()
        assertThat(database.debtDao().getAllDebts()).hasSize(1)
        assertThat(database.transactionDao().getAll()).hasSize(1)
        val outbox = database.syncOutboxDao().getAll()
        assertThat(outbox).hasSize(1)
        assertThat(outbox.single().action).isEqualTo(SyncOutboxEntity.ACTION_UPSERT)
        assertThat(syncPort.scheduleSyncCalls.get()).isEqualTo(1)
        assertThat(syncPort.scheduledInsideTransaction.get()).isFalse()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun restoredDraftAfterDatabaseReopenReturnsOriginalDebtWithoutRepeatingWalletWrites() = runTest {
        val file = "debt-replay-${UUID.randomUUID()}.db"
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            database.close()
            openDatabase(file)
            seedWallet(1L, false)
            seedWallet(2L, true, remoteId = "remote-w-2", role = SharedWalletRole.OWNER)
            val independent = submitIndependentDraft()
            val local = createDebtUseCase(sampleDebt(walletId = 1L), "local", true).getOrThrow()
            val shared = createDebtUseCase(sampleDebt(walletId = 2L), "shared", true).getOrThrow()
            assertThat(syncPort.scheduleSyncCalls.get()).isEqualTo(1)
            val outbox = database.syncOutboxDao().getAll().single()

            database.close()
            openDatabase(file)
            assertThat(submitIndependentDraft()).isEqualTo(independent)
            for ((walletId, draftId, savedId) in listOf(Triple(1L, "local", local), Triple(2L, "shared", shared))) {
                val restored = sampleDebt(walletId = walletId).copy(createdAt = Instant.fromEpochMilliseconds(20_000L))
                assertThat(createDebtUseCase(restored, draftId, true, "New locale").getOrThrow()).isEqualTo(savedId)
            }
            assertThat(database.debtDao().getAllDebts()).hasSize(3)
            assertThat(database.transactionDao().getAll()).hasSize(2)
            assertThat(database.syncOutboxDao().getAll()).containsExactly(outbox)
            assertThat(syncPort.scheduleSyncCalls.get()).isEqualTo(0)
        } finally {
            Dispatchers.resetMain()
            database.close()
            RuntimeEnvironment.getApplication().deleteDatabase(file)
        }
    }

    private suspend fun submitIndependentDraft(): DebtUiEvent.DebtCreated {
        val model = DebtViewModel(
            GetDebtsUseCase(debtRepository),
            GetDebtSummaryUseCase(debtRepository),
            createDebtUseCase,
            recordDebtPaymentUseCase,
            DeleteDebtUseCase(debtRepository, Dispatchers.IO),
            debtRepository,
            walletRepository,
            RuntimeEnvironment.getApplication(),
        )
        try {
            model.createDebt("Synthetic", null, DebtType.LEND, Money(100L), null, null, "", false, "independent")
            return model.events.first()
        } finally {
            // No UI acknowledgement before this ViewModel disappears.
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun concurrentCreationUsesDraftIdentityAndRejectsEditsOrDeletedDebt() = runTest {
        seedWallet(2L, true, remoteId = "remote-w-2", role = SharedWalletRole.OWNER)
        val debt = sampleDebt(walletId = 2L)
        val attempts = List(2) {
            async(Dispatchers.IO) { createDebtUseCase(debt, "same", true).getOrThrow() }
        }
        val id = attempts.first().await()
        assertThat(attempts.last().await()).isEqualTo(id)
        assertThat(syncPort.scheduleSyncCalls.get()).isEqualTo(1)
        assertThat(database.transactionDao().getAll()).hasSize(1)
        assertThat(database.syncOutboxDao().getAll()).hasSize(1)
        for (edited in listOf(
            debt.copy(personName = "Other"),
            debt.copy(phoneNumber = "001"),
            debt.copy(type = DebtType.BORROW),
            debt.copy(originalAmount = Money(99L)),
            debt.copy(walletId = 1L),
            debt.copy(dueDate = Instant.fromEpochMilliseconds(42L)),
            debt.copy(note = "Edited"),
        )) {
            assertFailsWith<DebtDraftConflictException> { createDebtUseCase(edited, "same", true).getOrThrow() }
        }
        assertFailsWith<DebtDraftConflictException> { createDebtUseCase(debt, "same", false).getOrThrow() }
        debtRepository.deleteDebt(id)
        assertFailsWith<DebtDraftConflictException> { createDebtUseCase(debt, "same", true).getOrThrow() }
        assertThat(database.debtDao().getAllDebts()).isEmpty()
        assertThat(database.transactionDao().getAll()).hasSize(1)
        assertThat(database.syncOutboxDao().getAll()).hasSize(1)
        assertThat(createDebtUseCase(debt, "new", true).getOrThrow()).isNotEqualTo(id)
        assertThat(syncPort.scheduleSyncCalls.get()).isEqualTo(2)
    }

    @Test
    fun failedReceiptInsertRollsBackDebtWalletAndOutboxThenAllowsSameDraftRetry() = runTest {
        seedWallet(2L, true, remoteId = "remote-w-2", role = SharedWalletRole.OWNER)
        val debt = sampleDebt(walletId = 2L)
        database.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_receipt BEFORE INSERT ON debt_create_receipts " +
                "BEGIN SELECT RAISE(ABORT, 'synthetic receipt failure'); END",
        )
        assertFailsWith<SQLiteConstraintException> { createDebtUseCase(debt, "retry", true).getOrThrow() }
        assertThat(database.debtDao().getCreateReceipt("retry")).isNull()
        assertThat(database.debtDao().getAllDebts()).isEmpty()
        assertThat(database.transactionDao().getAll()).isEmpty()
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
        assertThat(syncPort.scheduleSyncCalls.get()).isEqualTo(0)

        database.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_receipt")
        val id = createDebtUseCase(debt, "retry", true).getOrThrow()
        assertThat(database.debtDao().getCreateReceipt("retry")?.debtId).isEqualTo(id)
        assertThat(syncPort.scheduleSyncCalls.get()).isEqualTo(1)
    }

    @Test
    fun linkedDebtWritesRefreshWidgetsOnlyAfterCommitAndNeverOnReplayOrRollback() = runTest {
        seedWallet(2L, true, remoteId = "remote-w-2", role = SharedWalletRole.OWNER)
        val debt = sampleDebt(walletId = 2L)
        val refreshedInsideTransaction = CopyOnWriteArrayList<Boolean>()
        mockkObject(WidgetUpdateHelper)
        try {
            every { WidgetUpdateHelper.notifyWidgetsDataChanged(any()) } answers {
                refreshedInsideTransaction += database.inTransaction()
            }
            database.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_receipt BEFORE INSERT ON debt_create_receipts " +
                    "BEGIN SELECT RAISE(ABORT, 'synthetic receipt failure'); END",
            )
            assertFailsWith<SQLiteConstraintException> { createDebtUseCase(debt, "widget", true).getOrThrow() }
            assertThat(refreshedInsideTransaction).isEmpty()

            database.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_receipt")
            val id = createDebtUseCase(debt, "widget", true).getOrThrow()
            assertThat(refreshedInsideTransaction).containsExactly(false)
            assertThat(createDebtUseCase(debt, "widget", true).getOrThrow()).isEqualTo(id)
            assertThat(refreshedInsideTransaction).containsExactly(false)

            val payment = samplePayment(id, 2L, 100L)
            database.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_payment BEFORE INSERT ON debt_payments " +
                    "BEGIN SELECT RAISE(ABORT, 'synthetic payment failure'); END",
            )
            assertFailsWith<SQLiteConstraintException> {
                recordDebtPaymentUseCase(debt.copy(id = id), payment, true).getOrThrow()
            }
            assertThat(refreshedInsideTransaction).containsExactly(false)

            database.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_payment")
            recordDebtPaymentUseCase(debt.copy(id = id), payment, true).getOrThrow()
            assertThat(refreshedInsideTransaction).containsExactly(false, false)
        } finally {
            unmockkObject(WidgetUpdateHelper)
        }
    }

    @Test
    fun createDebtAtomically_rollsBackWhenSharedPermissionDenied() = runTest {
        seedWallet(id = 2L, isShared = true, remoteId = "remote-w-2", role = SharedWalletRole.VIEWER)

        val result = createDebtUseCase(
            debt = sampleDebt(walletId = 2L),
            draftId = "draft",
            syncWithWallet = true,
            transactionNote = "Cho vay Lan",
        )

        assertThat(result.isFailure).isTrue()
        assertThat(result.exceptionOrNull()).isInstanceOf(SharedWalletPermissionDeniedException::class.java)
        assertThat(database.debtDao().getAllDebts()).isEmpty()
        assertThat(database.transactionDao().getAll()).isEmpty()
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
        assertThat(syncPort.scheduleSyncCalls.get()).isEqualTo(0)
    }

    @Test
    fun syncedCreationAndPaymentRejectArchivedWalletWithoutWrites() = runTest {
        seedWallet(id = 2L, isShared = true, remoteId = "remote-w-2", role = SharedWalletRole.OWNER)
        database.walletDao().setArchived(2L, true)

        val creation = createDebtUseCase(sampleDebt(walletId = 2L), "draft", syncWithWallet = true)

        assertThat(creation.exceptionOrNull()).isInstanceOf(IllegalArgumentException::class.java)
        assertThat(database.debtDao().getAllDebts()).isEmpty()
        val independentDebt = sampleDebt(walletId = null)
        val debt = independentDebt.copy(id = createDebtUseCase(independentDebt, "independent").getOrThrow())
        val payment = recordDebtPaymentUseCase(debt, samplePayment(debt.id, 2L, 10L), syncWithWallet = true)

        assertThat(payment.exceptionOrNull()).isInstanceOf(IllegalArgumentException::class.java)
        assertThat(database.debtDao().getAllPayments()).isEmpty()
        assertThat(database.transactionDao().getAll()).isEmpty()
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
        assertThat(syncPort.scheduleSyncCalls.get()).isEqualTo(0)
    }

    @Test
    fun createDebtAtomically_rollsBackWalletTxAndOutboxWhenDebtInsertFails() = runTest {
        seedWallet(id = 2L, isShared = true, remoteId = "remote-w-2", role = SharedWalletRole.OWNER)
        database.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_debt_insert BEFORE INSERT ON debts " +
                "BEGIN SELECT RAISE(ABORT, 'synthetic debt insert failure'); END",
        )

        val failure = assertFailsWith<SQLiteConstraintException> {
            createDebtUseCase(sampleDebt(walletId = 2L), "draft", syncWithWallet = true).getOrThrow()
        }

        assertThat(failure).hasMessageThat().contains("synthetic debt insert failure")
        assertThat(database.debtDao().getAllDebts()).isEmpty()
        assertThat(database.transactionDao().getAll()).isEmpty()
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
        assertThat(syncPort.scheduleSyncCalls.get()).isEqualTo(0)
    }

    @Test
    fun recordPaymentAtomically_commitsPaymentTxOutboxAndSettlesDebt() = runTest {
        seedWallet(id = 2L, isShared = true, remoteId = "remote-w-2", role = SharedWalletRole.OWNER)
        val debtId = debtRepository.upsertDebt(sampleDebt(walletId = 2L, amountCents = 500_000_00L))
        val debt = sampleDebt(id = debtId, walletId = 2L, amountCents = 500_000_00L)
        val payment = samplePayment(debtId = debtId, walletId = 2L, amountCents = 500_000_00L)

        val result = recordDebtPaymentUseCase(
            debt = debt,
            payment = payment,
            syncWithWallet = true,
            transactionNote = "Thu no Lan",
        )

        assertThat(result.isSuccess).isTrue()
        val storedDebt = database.debtDao().getWithPaymentsById(debtId)
        assertThat(storedDebt?.debt?.isSettled).isTrue()
        assertThat(storedDebt?.payments).hasSize(1)
        assertThat(storedDebt?.payments?.single()?.transactionId).isNotNull()
        assertThat(database.transactionDao().getAll()).hasSize(1)
        assertThat(database.syncOutboxDao().getAll()).hasSize(1)
        assertThat(syncPort.scheduleSyncCalls.get()).isEqualTo(1)
        assertThat(syncPort.scheduledInsideTransaction.get()).isFalse()
    }

    @Test
    fun recordPaymentAtomically_rollsBackWhenSharedPermissionDenied() = runTest {
        seedWallet(id = 2L, isShared = true, remoteId = "remote-w-2", role = SharedWalletRole.VIEWER)
        val debtId = debtRepository.upsertDebt(sampleDebt(walletId = 2L, amountCents = 500_000_00L))
        val debt = sampleDebt(id = debtId, walletId = 2L, amountCents = 500_000_00L)
        val payment = samplePayment(debtId = debtId, walletId = 2L, amountCents = 500_000_00L)

        val result = recordDebtPaymentUseCase(
            debt = debt,
            payment = payment,
            syncWithWallet = true,
            transactionNote = "Thu no Lan",
        )

        assertThat(result.isFailure).isTrue()
        assertThat(result.exceptionOrNull()).isInstanceOf(SharedWalletPermissionDeniedException::class.java)
        assertThat(database.debtDao().getAllPayments()).isEmpty()
        assertThat(database.debtDao().getById(debtId)?.isSettled).isFalse()
        assertThat(database.transactionDao().getAll()).isEmpty()
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
        assertThat(syncPort.scheduleSyncCalls.get()).isEqualTo(0)
    }

    @Test
    fun recordPaymentAtomically_rollsBackTxAndOutboxWhenPaymentInsertFails() = runTest {
        seedWallet(id = 2L, isShared = true, remoteId = "remote-w-2", role = SharedWalletRole.OWNER)
        val debtId = debtRepository.upsertDebt(sampleDebt(walletId = 2L))
        val debt = sampleDebt(id = debtId, walletId = 2L)
        val payment = samplePayment(debtId = debtId, walletId = 2L, amountCents = 100_000_00L)
        database.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_payment_insert BEFORE INSERT ON debt_payments " +
                "BEGIN SELECT RAISE(ABORT, 'synthetic payment insert failure'); END",
        )

        val failure = assertFailsWith<SQLiteConstraintException> {
            recordDebtPaymentUseCase(debt, payment, syncWithWallet = true).getOrThrow()
        }

        assertThat(failure).hasMessageThat().contains("synthetic payment insert failure")
        assertThat(database.debtDao().getAllPayments()).isEmpty()
        assertThat(database.transactionDao().getAll()).isEmpty()
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
        assertThat(syncPort.scheduleSyncCalls.get()).isEqualTo(0)
    }

    @Test
    fun syncedPaymentRejectsStaleDebtDirectionAndCanRetryWithCurrentDebt() = runTest {
        seedWallet(id = 2L, isShared = true, remoteId = "remote-w-2", role = SharedWalletRole.OWNER)
        val debtId = debtRepository.upsertDebt(sampleDebt(walletId = 2L))
        val staleDebt = sampleDebt(id = debtId, walletId = 2L)
        val currentDebt = staleDebt.copy(type = DebtType.BORROW)
        debtRepository.upsertDebt(currentDebt)
        val payment = samplePayment(debtId, 2L, 10L)

        val result = recordDebtPaymentUseCase(staleDebt, payment, syncWithWallet = true)

        assertThat(result.exceptionOrNull()).isInstanceOf(IllegalArgumentException::class.java)
        assertThat(database.debtDao().getAllPayments()).isEmpty()
        assertThat(database.transactionDao().getAll()).isEmpty()
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
        assertThat(syncPort.scheduleSyncCalls.get()).isEqualTo(0)
        recordDebtPaymentUseCase(currentDebt, payment, syncWithWallet = true).getOrThrow()
        assertThat(database.transactionDao().getAll().single().type).isEqualTo(TransactionType.EXPENSE.name)
    }

    @Test
    fun deletePayment_softDeletesSharedTxIntoOutboxAndUnsettlesDebt() = runTest {
        seedWallet(id = 2L, isShared = true, remoteId = "remote-w-2", role = SharedWalletRole.OWNER)
        val debtId = debtRepository.upsertDebt(sampleDebt(walletId = 2L, amountCents = 500_000_00L))
        val paymentId = debtRepository.recordPaymentAtomically(
            samplePayment(debtId = debtId, walletId = 2L, amountCents = 500_000_00L),
        ) {
            addTransactionUseCase.invokeInTransaction(sampleTransaction(walletId = 2L, type = TransactionType.INCOME), deferWidgetRefresh = true)
        }
        val txId = requireNotNull(database.debtDao().getPaymentById(paymentId)?.transactionId)
        assertThat(database.debtDao().getById(debtId)?.isSettled).isTrue()

        debtRepository.deletePayment(paymentId)

        assertThat(database.debtDao().getPaymentById(paymentId)).isNull()
        assertThat(database.debtDao().getById(debtId)?.isSettled).isFalse()
        val deletedTx = database.transactionDao().getById(txId)
        assertThat(deletedTx?.deletedAtEpochMs).isNotNull()
        assertThat(database.transactionDao().getAll()).isEmpty()
        val deleteOutbox = database.syncOutboxDao().getAll().filter { it.action == SyncOutboxEntity.ACTION_DELETE }
        assertThat(deleteOutbox).hasSize(1)
        assertThat(deleteOutbox.single().entityId).isEqualTo(txId.toString())
        assertThat(syncPort.scheduleSyncCalls.get()).isEqualTo(1)
        assertThat(syncPort.scheduledInsideTransaction.get()).isFalse()
    }

    @Test
    fun deletePayment_hardDeletesPersonalTxAndUnsettlesDebt() = runTest {
        seedWallet(id = 1L, isShared = false)
        val debtId = debtRepository.upsertDebt(sampleDebt(walletId = 1L, amountCents = 300_000_00L))
        val paymentId = debtRepository.recordPaymentAtomically(
            samplePayment(debtId = debtId, walletId = 1L, amountCents = 300_000_00L),
        ) {
            addTransactionUseCase.invokeInTransaction(sampleTransaction(walletId = 1L, type = TransactionType.INCOME), deferWidgetRefresh = true)
        }
        val txId = requireNotNull(database.debtDao().getPaymentById(paymentId)?.transactionId)

        debtRepository.deletePayment(paymentId)

        assertThat(database.debtDao().getPaymentById(paymentId)).isNull()
        assertThat(database.debtDao().getById(debtId)?.isSettled).isFalse()
        assertThat(database.transactionDao().getById(txId)).isNull()
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
        assertThat(syncPort.scheduleSyncCalls.get()).isEqualTo(0)
    }

    @Test
    fun deleteDebt_softDeletesSharedAndHardDeletesPersonalLinkedTransactionsAtomically() = runTest {
        seedWallet(id = 1L, isShared = false)
        seedWallet(id = 2L, isShared = true, remoteId = "remote-w-2", role = SharedWalletRole.OWNER)
        val debtId = debtRepository.upsertDebt(sampleDebt(walletId = 1L, amountCents = 600_000_00L))
        val personalPaymentId = debtRepository.recordPaymentAtomically(
            samplePayment(debtId = debtId, walletId = 1L, amountCents = 200_000_00L),
        ) {
            addTransactionUseCase.invokeInTransaction(sampleTransaction(walletId = 1L, type = TransactionType.INCOME), deferWidgetRefresh = true)
        }
        val sharedPaymentId = debtRepository.recordPaymentAtomically(
            samplePayment(debtId = debtId, walletId = 2L, amountCents = 400_000_00L),
        ) {
            addTransactionUseCase.invokeInTransaction(sampleTransaction(walletId = 2L, type = TransactionType.INCOME), deferWidgetRefresh = true)
        }
        val personalTxId = requireNotNull(database.debtDao().getPaymentById(personalPaymentId)?.transactionId)
        val sharedTxId = requireNotNull(database.debtDao().getPaymentById(sharedPaymentId)?.transactionId)

        debtRepository.deleteDebt(debtId)

        assertThat(database.debtDao().getById(debtId)).isNull()
        assertThat(database.debtDao().getAllPayments()).isEmpty()
        assertThat(database.transactionDao().getById(personalTxId)).isNull()
        assertThat(database.transactionDao().getById(sharedTxId)?.deletedAtEpochMs).isNotNull()
        val deleteOutbox = database.syncOutboxDao().getAll().filter { it.action == SyncOutboxEntity.ACTION_DELETE }
        assertThat(deleteOutbox).hasSize(1)
        assertThat(deleteOutbox.single().entityId).isEqualTo(sharedTxId.toString())
        assertThat(syncPort.scheduleSyncCalls.get()).isEqualTo(1)
        assertThat(syncPort.scheduledInsideTransaction.get()).isFalse()
    }

    @Test
    fun deleteDebt_rollsBackPersonalDeletionWhenSharedDeletePermissionDenied() = runTest {
        seedWallet(id = 1L, isShared = false)
        seedWallet(id = 2L, isShared = true, remoteId = "remote-w-2", role = SharedWalletRole.OWNER)
        val debtId = debtRepository.upsertDebt(sampleDebt(walletId = 1L, amountCents = 600_000_00L))
        val personalPaymentId = debtRepository.recordPaymentAtomically(
            samplePayment(debtId = debtId, walletId = 1L, amountCents = 200_000_00L),
        ) {
            addTransactionUseCase.invokeInTransaction(sampleTransaction(walletId = 1L, type = TransactionType.INCOME), deferWidgetRefresh = true)
        }
        val sharedPaymentId = debtRepository.recordPaymentAtomically(
            samplePayment(debtId = debtId, walletId = 2L, amountCents = 400_000_00L),
        ) {
            addTransactionUseCase.invokeInTransaction(sampleTransaction(walletId = 2L, type = TransactionType.INCOME), deferWidgetRefresh = true)
        }
        val personalTxId = requireNotNull(database.debtDao().getPaymentById(personalPaymentId)?.transactionId)
        val sharedTxId = requireNotNull(database.debtDao().getPaymentById(sharedPaymentId)?.transactionId)
        // Downgrade shared wallet role to VIEWER before attempting debt deletion.
        seedWallet(id = 2L, isShared = true, remoteId = "remote-w-2", role = SharedWalletRole.VIEWER)

        assertFailsWith<SharedWalletPermissionDeniedException> {
            debtRepository.deleteDebt(debtId)
        }

        assertThat(database.debtDao().getById(debtId)).isNotNull()
        assertThat(database.debtDao().getAllPayments()).hasSize(2)
        assertThat(database.transactionDao().getById(personalTxId)).isNotNull()
        assertThat(database.transactionDao().getById(sharedTxId)?.deletedAtEpochMs).isNull()
        assertThat(syncPort.scheduleSyncCalls.get()).isEqualTo(0)
    }

    @Test
    fun settleSplitsAtomically_settlesUnpaidSplitsOnceAndIsIdempotentOnRepeat() = runTest {
        seedWallet(id = 1L, isShared = false)
        val parentTxId = database.transactionDao().upsert(
            TransactionEntity(
                amountCents = 150_000_00L,
                type = TransactionType.EXPENSE.name,
                category = Category.FOOD.name,
                note = "Group lunch",
                occurredAt = 1_000L,
                walletId = 1L,
                createdAt = 1_000L,
            ),
        )
        seedSplit(id = 10L, transactionId = parentTxId, isPaid = false, paidAt = null)
        seedSplit(id = 20L, transactionId = parentTxId, isPaid = false, paidAt = null)
        seedSplit(id = 30L, transactionId = parentTxId, isPaid = true, paidAt = 5_000L)

        val paidAt = Instant.fromEpochMilliseconds(25_000L)
        val firstCount = settleBillSplitsUseCase(listOf(10L, 10L, 20L, 30L), paidAt = paidAt).getOrThrow()
        val secondCount = settleBillSplitsUseCase(listOf(10L, 20L, 30L), paidAt = paidAt).getOrThrow()

        assertThat(firstCount).isEqualTo(2)
        assertThat(secondCount).isEqualTo(0)
        assertThat(database.billSplitDao().getById(10L)?.paidAt).isEqualTo(25_000L)
        assertThat(database.billSplitDao().getById(20L)?.paidAt).isEqualTo(25_000L)
        assertThat(database.billSplitDao().getById(30L)?.paidAt).isEqualTo(5_000L)
    }

    @Test
    fun settleSplitsWithReconciliation_enforcesExactAmountNoReuseAndLinksPersistently() = runTest {
        seedWallet(id = 1L, isShared = false)
        val parentTxId = database.transactionDao().upsert(
            TransactionEntity(
                amountCents = 150_000_00L,
                type = TransactionType.EXPENSE.name,
                category = Category.FOOD.name,
                note = "Dinner",
                occurredAt = 1_000L,
                walletId = 1L,
                createdAt = 1_000L,
            ),
        )
        val matchingIncomeId = database.transactionDao().upsert(
            TransactionEntity(
                amountCents = 100_000_00L,
                type = TransactionType.INCOME.name,
                category = Category.OTHER.name,
                note = "Repayment",
                occurredAt = 2_000L,
                walletId = 1L,
                createdAt = 2_000L,
            ),
        )
        val wrongAmountIncomeId = database.transactionDao().upsert(
            TransactionEntity(
                amountCents = 60_000_00L,
                type = TransactionType.INCOME.name,
                category = Category.OTHER.name,
                note = "Short repayment",
                occurredAt = 2_500L,
                walletId = 1L,
                createdAt = 2_500L,
            ),
        )
        seedSplit(id = 101L, transactionId = parentTxId, isPaid = false, paidAt = null)
        seedSplit(id = 102L, transactionId = parentTxId, isPaid = false, paidAt = null)
        seedSplit(id = 103L, transactionId = parentTxId, isPaid = false, paidAt = null)
        seedSplit(id = 104L, transactionId = parentTxId, isPaid = false, paidAt = null)
        val paidAt = Instant.fromEpochMilliseconds(30_000L)

        val mismatch = settleBillSplitsUseCase.settleWithReconciliation(
            splitIds = listOf(101L, 102L),
            incomeTxId = wrongAmountIncomeId,
            paidAt = paidAt,
        ).getOrThrow()
        assertThat(mismatch).isEqualTo(
            com.notepay.domain.model.BillSplitSettlementResult.AmountMismatch(
                expectedCents = 100_000_00L,
                actualCents = 60_000_00L,
            ),
        )
        assertThat(database.billSplitDao().getById(101L)?.isPaid).isFalse()

        val settled = settleBillSplitsUseCase.settleWithReconciliation(
            splitIds = listOf(101L, 102L, 101L),
            incomeTxId = matchingIncomeId,
            paidAt = paidAt,
        ).getOrThrow()
        assertThat(settled).isEqualTo(
            com.notepay.domain.model.BillSplitSettlementResult.Settled(updatedCount = 2, reconciled = true),
        )
        assertThat(database.billSplitDao().getById(101L)?.reconciliationTxId).isEqualTo(matchingIncomeId)
        assertThat(database.billSplitDao().getById(102L)?.reconciliationTxId).isEqualTo(matchingIncomeId)

        val reused = settleBillSplitsUseCase.settleWithReconciliation(
            splitIds = listOf(103L, 104L),
            incomeTxId = matchingIncomeId,
            paidAt = paidAt,
        ).getOrThrow()
        assertThat(reused).isEqualTo(com.notepay.domain.model.BillSplitSettlementResult.IncomeAlreadyUsed)
        assertThat(database.billSplitDao().getById(103L)?.isPaid).isFalse()
    }

    @Test
    fun reconciliationLocksEconomicMutationAndDeleteWithoutUndo() = runTest {
        seedWallet(id = 1L, isShared = false)
        seedWallet(id = 2L, isShared = false)
        val expense = sampleTransaction(1L, TransactionType.EXPENSE)
        val income = sampleTransaction(1L, TransactionType.INCOME)
        val expenseId = addTransactionUseCase(expense).getOrThrow()
        val incomeId = addTransactionUseCase(income).getOrThrow()
        val paidAt = Instant.fromEpochMilliseconds(30_000L)
        for (id in 1L..4L) seedSplit(id, expenseId, false, null)
        val settled = settleBillSplitsUseCase.settleWithReconciliation(listOf(1L, 2L), incomeId, paidAt).getOrThrow()
        assertThat(settled).isEqualTo(com.notepay.domain.model.BillSplitSettlementResult.Settled(2, true))

        // Real use case: deletion fails before the UI may offer an Undo identity reset.
        assertThat(deleteTransactionUseCase(incomeId).exceptionOrNull()).isInstanceOf(ReconciledTransactionException::class.java)
        assertThat(deleteTransactionUseCase(expenseId).exceptionOrNull()).isInstanceOf(ReconciledTransactionException::class.java)
        val savedIncome = income.copy(id = incomeId)
        for (invalid in listOf(
            savedIncome.copy(amount = Money(50_000_00L)),
            savedIncome.copy(type = TransactionType.EXPENSE, category = Category.FOOD),
            savedIncome.copy(walletId = 2L),
        )) {
            assertThat(addTransactionUseCase(invalid).exceptionOrNull()).isInstanceOf(ReconciledTransactionException::class.java)
        }
        assertFailsWith<ReconciledTransactionException> { billSplitRepository.delete(1L) }
        assertFailsWith<ReconciledTransactionException> { walletRepository.delete(1L) }
        val wallet = requireNotNull(walletRepository.getById(1L))
        assertFailsWith<ReconciledTransactionException> { walletRepository.upsert(wallet.copy(currencyCode = "USD")) }

        // Non-economic metadata is editable and the links must remain intact.
        assertThat(addTransactionUseCase(savedIncome.copy(note = "Corrected note")).isSuccess).isTrue()
        assertThat(database.transactionDao().getById(incomeId)?.note).isEqualTo("Corrected note")
        assertThat(database.transactionDao().getById(incomeId)?.amountCents).isEqualTo(income.amount.amountInCents)
        assertThat(database.billSplitDao().getById(1L)?.reconciliationTxId).isEqualTo(incomeId)
        assertThat(database.billSplitDao().getById(2L)?.reconciliationTxId).isEqualTo(incomeId)
        val reused = settleBillSplitsUseCase.settleWithReconciliation(listOf(3L, 4L), incomeId, paidAt).getOrThrow()
        assertThat(reused).isEqualTo(com.notepay.domain.model.BillSplitSettlementResult.IncomeAlreadyUsed)
        assertThat(database.billSplitDao().getById(3L)?.isPaid).isFalse()

        val unrelated = addTransactionUseCase(income).getOrThrow()
        assertThat(deleteTransactionUseCase(unrelated).isSuccess).isTrue()
    }

    @Test
    fun debtPaymentAndDebtDeletionRollBackWhenIncomeReconciled() = runTest {
        seedWallet(id = 1L, isShared = false)
        val debtId = debtRepository.upsertDebt(sampleDebt(walletId = 1L, amountCents = 100_000_00L))
        val debt = sampleDebt(id = debtId, walletId = 1L, amountCents = 100_000_00L)
        val paymentId = recordDebtPaymentUseCase(
            debt, samplePayment(debtId = debtId, walletId = 1L, amountCents = 100_000_00L),
            syncWithWallet = true,
        ).getOrThrow()
        val incomeId = requireNotNull(database.debtDao().getPaymentById(paymentId)?.transactionId)
        val expenseId = addTransactionUseCase(sampleTransaction(1L, TransactionType.EXPENSE)).getOrThrow()
        seedSplit(1L, expenseId, false, null)
        seedSplit(2L, expenseId, false, null)
        val outcome = settleBillSplitsUseCase.settleWithReconciliation(
            listOf(1L, 2L), incomeId, Instant.fromEpochMilliseconds(30_000L),
        ).getOrThrow()
        assertThat(outcome).isEqualTo(com.notepay.domain.model.BillSplitSettlementResult.Settled(2, true))
        assertFailsWith<ReconciledTransactionException> { debtRepository.deletePayment(paymentId) }
        assertFailsWith<ReconciledTransactionException> { debtRepository.deleteDebt(debtId) }
        assertThat(database.debtDao().getPaymentById(paymentId)?.transactionId).isEqualTo(incomeId)
        assertThat(database.debtDao().getById(debtId)?.isSettled).isTrue()
        assertThat(database.transactionDao().getById(incomeId)).isNotNull()
        assertThat(database.billSplitDao().countByReconciliationTxId(incomeId)).isEqualTo(2)
    }

    @Test
    fun deletingBorrowRepaymentCannotCascadeReconciledParentSplits() = runTest {
        seedWallet(1L, false)
        val draftDebt = sampleDebt(walletId = 1L, amountCents = 100_000_00L).copy(type = DebtType.BORROW)
        val debtId = debtRepository.upsertDebt(draftDebt)
        val paymentId = recordDebtPaymentUseCase(
            draftDebt.copy(id = debtId), samplePayment(debtId = debtId, walletId = 1L, amountCents = 100_000_00L),
            syncWithWallet = true,
        ).getOrThrow()
        val expenseId = requireNotNull(database.debtDao().getPaymentById(paymentId)?.transactionId)
        val incomeId = addTransactionUseCase(sampleTransaction(1L, TransactionType.INCOME)).getOrThrow()
        val otherExpenseId = addTransactionUseCase(sampleTransaction(1L, TransactionType.EXPENSE)).getOrThrow()
        seedSplit(1L, expenseId, false, null)
        seedSplit(2L, expenseId, false, null)
        seedSplit(3L, otherExpenseId, false, null)
        seedSplit(4L, otherExpenseId, false, null)
        val paidAt = Instant.fromEpochMilliseconds(30_000L)
        assertThat(settleBillSplitsUseCase.settleWithReconciliation(listOf(1L, 2L), incomeId, paidAt).getOrThrow())
            .isEqualTo(com.notepay.domain.model.BillSplitSettlementResult.Settled(2, true))
        assertFailsWith<ReconciledTransactionException> { debtRepository.deletePayment(paymentId) }
        assertFailsWith<ReconciledTransactionException> { debtRepository.deleteDebt(debtId) }
        assertThat(database.debtDao().getPaymentById(paymentId)?.transactionId).isEqualTo(expenseId)
        assertThat(database.transactionDao().getById(expenseId)).isNotNull()
        assertThat(database.billSplitDao().countByReconciliationTxId(incomeId)).isEqualTo(2)
        assertThat(settleBillSplitsUseCase.settleWithReconciliation(listOf(3L, 4L), incomeId, paidAt).getOrThrow())
            .isEqualTo(com.notepay.domain.model.BillSplitSettlementResult.IncomeAlreadyUsed)
    }

    @Test
    fun reconciliationRejectsSharedAndPreviouslyRemoteWalletsButManualStillWorks() = runTest {
        seedWallet(1L, false)
        seedWallet(2L, true, "shared-2", SharedWalletRole.OWNER)
        seedWallet(3L, false, "demoted-3")
        val localExpense = addTransactionUseCase(sampleTransaction(1L, TransactionType.EXPENSE)).getOrThrow()
        val localIncome = addTransactionUseCase(sampleTransaction(1L, TransactionType.INCOME)).getOrThrow()
        val sharedExpense = addTransactionUseCase(sampleTransaction(2L, TransactionType.EXPENSE)).getOrThrow()
        val sharedIncome = addTransactionUseCase(sampleTransaction(2L, TransactionType.INCOME)).getOrThrow()
        val demotedIncome = addTransactionUseCase(sampleTransaction(3L, TransactionType.INCOME)).getOrThrow()
        seedSplit(1L, localExpense, false, null)
        seedSplit(2L, localExpense, false, null)
        seedSplit(3L, sharedExpense, false, null)
        seedSplit(4L, sharedExpense, false, null)
        val paidAt = Instant.fromEpochMilliseconds(30_000L)
        for ((ids, incomeId) in listOf(
            listOf(1L, 2L) to sharedIncome, listOf(1L, 2L) to demotedIncome, listOf(3L, 4L) to localIncome,
        )) {
            val result = settleBillSplitsUseCase.settleWithReconciliation(ids, incomeId, paidAt).getOrThrow()
            assertThat(result).isEqualTo(com.notepay.domain.model.BillSplitSettlementResult.SharedWalletUnsupported)
            assertThat(database.billSplitDao().getById(ids.first())?.isPaid).isFalse()
        }
        val manual = settleBillSplitsUseCase.settleWithReconciliation(listOf(3L, 4L), null, paidAt).getOrThrow()
        assertThat(manual).isEqualTo(com.notepay.domain.model.BillSplitSettlementResult.Settled(2, false))
        assertThat(database.billSplitDao().getById(3L)?.reconciliationTxId).isNull()
    }

    @Test
    fun settleSplitsWithReconciliation_reportsPartialForManualAndRejectsPartialForReconciliation() = runTest {
        seedWallet(id = 1L, isShared = false)
        val parentTxId = database.transactionDao().upsert(
            TransactionEntity(
                amountCents = 100_000_00L,
                type = TransactionType.EXPENSE.name,
                category = Category.FOOD.name,
                note = "Lunch",
                occurredAt = 1_000L,
                walletId = 1L,
                createdAt = 1_000L,
            ),
        )
        val incomeId = database.transactionDao().upsert(
            TransactionEntity(
                amountCents = 50_000_00L,
                type = TransactionType.INCOME.name,
                category = Category.OTHER.name,
                note = "Partial repayment",
                occurredAt = 2_000L,
                walletId = 1L,
                createdAt = 2_000L,
            ),
        )
        seedSplit(id = 201L, transactionId = parentTxId, isPaid = true, paidAt = 5_000L)
        seedSplit(id = 202L, transactionId = parentTxId, isPaid = false, paidAt = null)
        val paidAt = Instant.fromEpochMilliseconds(40_000L)

        val conflict = settleBillSplitsUseCase.settleWithReconciliation(
            splitIds = listOf(201L, 202L),
            incomeTxId = incomeId,
            paidAt = paidAt,
        ).getOrThrow()
        assertThat(conflict).isEqualTo(com.notepay.domain.model.BillSplitSettlementResult.PartialConflict)
        assertThat(database.billSplitDao().getById(202L)?.isPaid).isFalse()

        val partialManual = settleBillSplitsUseCase.settleWithReconciliation(
            splitIds = listOf(201L, 202L),
            incomeTxId = null,
            paidAt = paidAt,
        ).getOrThrow()
        assertThat(partialManual).isEqualTo(
            com.notepay.domain.model.BillSplitSettlementResult.Partial(updatedCount = 1, requestedCount = 2),
        )
        assertThat(database.billSplitDao().getById(202L)?.isPaid).isTrue()
        assertThat(database.billSplitDao().getById(202L)?.reconciliationTxId).isNull()
    }

    @Test
    fun concurrentPaymentsRespectRemainingPrincipalAndRollbackWallet() = runTest {
        seedWallet(1L, false)
        val id = debtRepository.upsertDebt(sampleDebt(walletId = 1L, amountCents = 100L))
        val debt = sampleDebt(id, 1L, 100L)
        val attempts = List(2) {
            async(Dispatchers.IO) { recordDebtPaymentUseCase(debt, samplePayment(id, 1L, 60L), true) }
        }
        assertThat(attempts.map { it.await() }.count { it.isSuccess }).isEqualTo(1)
        for (amount in listOf(0L, -1L)) {
            assertFailsWith<IllegalArgumentException> { samplePayment(id, 1L, amount) }
        }
        assertThat(recordDebtPaymentUseCase(debt, samplePayment(id, 1L, 41L), true).isFailure).isTrue()
        assertThat(database.transactionDao().getAll()).hasSize(1)
        assertThat(database.debtDao().getAllPayments().single().amountCents).isEqualTo(60L)
        recordDebtPaymentUseCase(debt, samplePayment(id, 1L, 40L), true).getOrThrow()
        assertThat(recordDebtPaymentUseCase(debt, samplePayment(id, 1L, 1L), true).isFailure).isTrue()
        assertThat(database.transactionDao().getAll()).hasSize(2)
        assertThat(requireNotNull(database.debtDao().getById(id)).isSettled).isTrue()
    }

    @Test
    fun requestedSyncNeverSilentlyFallsBackToUnlinkedWrite() = runTest {
        val id = createDebtUseCase(sampleDebt(walletId = null), "independent", false).getOrThrow()
        val debt = sampleDebt(id, null)
        for (invalid in listOf(null, 0L, -1L, 999L)) {
            assertThat(createDebtUseCase(sampleDebt(walletId = invalid), "invalid", true).isFailure).isTrue()
            assertThat(recordDebtPaymentUseCase(debt, samplePayment(id, invalid, 10L), true).isFailure).isTrue()
        }
        assertThat(database.debtDao().getAllDebts()).hasSize(1)
        assertThat(database.debtDao().getAllPayments()).isEmpty()
        assertThat(database.transactionDao().getAll()).isEmpty()
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
        assertThat(syncPort.scheduleSyncCalls.get()).isEqualTo(0)
        recordDebtPaymentUseCase(debt, samplePayment(id, null, 10L), false).getOrThrow()
        assertThat(database.debtDao().getAllPayments()).hasSize(1)
    }

    @Test
    fun incompatiblePaymentCurrencyFailsBeforeWalletWrite() = runTest {
        seedWallet(1L, false)
        seedWallet(2L, false)
        val wallet = requireNotNull(database.walletDao().getById(2L))
        database.walletDao().upsert(wallet.copy(currencyCode = "USD"))
        val debts = listOf(1L, null).map { walletId ->
            val draft = sampleDebt(walletId = walletId)
            draft.copy(id = debtRepository.upsertDebt(draft))
        }
        for (debt in debts) {
            assertThat(recordDebtPaymentUseCase(debt, samplePayment(debt.id, 2L, 10L), true).isFailure).isTrue()
        }
        assertThat(database.debtDao().getAllPayments()).isEmpty()
        assertThat(database.transactionDao().getAll()).isEmpty()
        database.walletDao().upsert(wallet)
        for (debt in debts) {
            recordDebtPaymentUseCase(debt, samplePayment(debt.id, 2L, 10L), true).getOrThrow()
        }
        assertThat(database.debtDao().getAllPayments().map { it.debtId }).containsExactlyElementsIn(debts.map { it.id })
        assertThat(database.transactionDao().getAll()).hasSize(2)
    }

    @Test
    fun debtAndPaymentWalletsKeepTheirCurrencyAndHistoryButAllowArchiving() = runTest {
        for (id in 1L..3L) {
            seedWallet(id, false)
            val wallet = requireNotNull(walletRepository.getById(id))
            walletRepository.upsert(wallet.copy(currencyCode = "USD"))
        }
        val draft = sampleDebt(walletId = 1L, amountCents = 100L)
        // The source wallet is still referenced after its original transaction is gone.
        val debt = draft.copy(id = debtRepository.upsertDebt(draft))
        recordDebtPaymentUseCase(debt, samplePayment(debt.id, 2L, 60L), syncWithWallet = true).getOrThrow()
        val before = database.debtDao().getWithPaymentsById(debt.id)
        val transactions = database.transactionDao().getAll()

        for (id in 1L..2L) {
            val wallet = requireNotNull(walletRepository.getById(id))
            assertFailsWith<WalletReferencedByDebtException> { walletRepository.delete(id) }
            assertFailsWith<WalletReferencedByDebtException> {
                walletRepository.upsert(wallet.copy(currencyCode = "VND"))
            }
            // Shared wallet metadata updates also write directly through WalletDao.
            val row = requireNotNull(database.walletDao().getById(id))
            assertFailsWith<WalletReferencedByDebtException> {
                database.walletDao().upsert(row.copy(currencyCode = "EUR"))
            }
            assertThat(walletRepository.getById(id)).isEqualTo(wallet)
            walletRepository.upsert(wallet.copy(name = "Renamed $id"))
            walletRepository.setArchived(id, true)
            val archived = requireNotNull(walletRepository.getById(id))
            assertThat(archived.name).isEqualTo("Renamed $id")
            assertThat(archived.isArchived).isTrue()
        }
        val unrelated = requireNotNull(walletRepository.getById(3L))
        walletRepository.upsert(unrelated.copy(currencyCode = "VND"))
        walletRepository.delete(3L)
        assertThat(walletRepository.getById(3L)).isNull()
        assertThat(database.debtDao().getWithPaymentsById(debt.id)).isEqualTo(before)
        assertThat(database.transactionDao().getAll()).containsExactlyElementsIn(transactions)
    }

    private suspend fun seedWallet(
        id: Long,
        isShared: Boolean,
        remoteId: String? = null,
        role: SharedWalletRole? = null,
    ) {
        database.walletDao().upsert(
            WalletEntity(
                id = id,
                name = if (isShared) "Shared Wallet $id" else "Personal Wallet $id",
                initialBalanceCents = 0L,
                iconKey = "wallet",
                colorKey = "primary",
                createdAt = 1_000L,
                isShared = isShared,
                remoteId = remoteId,
                sharedRole = role?.name,
            ),
        )
    }

    private suspend fun seedSplit(
        id: Long,
        transactionId: Long,
        isPaid: Boolean,
        paidAt: Long?,
    ) {
        database.billSplitDao().upsert(
            BillSplitEntity(
                id = id,
                transactionId = transactionId,
                debtorName = "Debtor $id",
                amountCents = 50_000_00L,
                isPaid = isPaid,
                memoCode = "NP-$id",
                paidAt = paidAt,
                createdAt = 1_000L,
            ),
        )
    }

    private fun sampleDebt(
        id: Long = 0L,
        walletId: Long?,
        amountCents: Long = 500_000_00L,
    ) = Debt(
        id = id,
        personName = "Lan",
        phoneNumber = null,
        type = DebtType.LEND,
        originalAmount = Money(amountCents),
        walletId = walletId,
        createdAt = Instant.fromEpochMilliseconds(10_000L),
        dueDate = null,
        note = "Test debt",
        isSettled = false,
    )

    private fun samplePayment(
        debtId: Long,
        walletId: Long?,
        amountCents: Long,
    ) = DebtPayment(
        id = 0L,
        debtId = debtId,
        amount = Money(amountCents),
        walletId = walletId,
        paidAt = Instant.fromEpochMilliseconds(20_000L),
        note = "Test payment",
    )

    private fun sampleTransaction(
        walletId: Long,
        type: TransactionType,
    ) = Transaction(
        id = 0L,
        amount = Money(100_000_00L),
        type = type,
        category = if (type == TransactionType.EXPENSE) Category.BILL else Category.INCOME_OTHER,
        note = "Debt sync tx",
        occurredAt = Instant.fromEpochMilliseconds(10_000L),
        walletId = walletId,
        createdAt = Instant.fromEpochMilliseconds(10_000L),
    )

    private class FakeInTransactionSyncPort(
        private val database: NotePayDatabase,
        private val transactionMapper: TransactionMapper,
    ) : SharedTransactionSyncPort {
        val scheduleSyncCalls = AtomicInteger(0)
        val scheduledInsideTransaction = AtomicBoolean(false)

        override fun prepareTransactionForUpsert(
            wallet: Wallet,
            incoming: Transaction,
            existing: Transaction?,
            nowEpochMs: Long,
        ): Transaction {
            if (!wallet.isShared) return incoming
            if (!SharedWalletPermissionGuard.canAddTransaction(wallet)) {
                throw SharedWalletPermissionDeniedException("Permission denied for ${wallet.sharedRole}")
            }
            return incoming.copy(
                operationId = existing?.operationId ?: incoming.operationId ?: UUID.randomUUID().toString(),
                syncStatus = SyncStatus.PENDING,
                updatedAtEpochMs = nowEpochMs,
                deletedAtEpochMs = null,
            )
        }

        override suspend fun saveSharedTransaction(wallet: Wallet, write: suspend () -> Long): Long = write()

        override suspend fun saveSharedTransferPair(
            fromWallet: Wallet,
            toWallet: Wallet,
            writePair: suspend () -> Pair<Long, Long>,
        ): Pair<Long, Long> = writePair()

        override suspend fun enqueueSharedTransactionInTransaction(
            wallet: Wallet,
            transactionId: Long,
        ) {
            if (!wallet.isShared) return
            val remoteWalletId = requireNotNull(wallet.remoteId)
            val entity = checkNotNull(database.transactionDao().getById(transactionId))
            val opId = entity.operationId ?: UUID.randomUUID().toString()
            database.syncOutboxDao().upsert(
                SyncOutboxEntity(
                    operationId = opId,
                    entityType = SyncOutboxEntity.ENTITY_TYPE_TRANSACTION,
                    entityId = transactionId.toString(),
                    walletRemoteId = remoteWalletId,
                    action = SyncOutboxEntity.ACTION_UPSERT,
                    payloadJson = "{}",
                    createdAtEpochMs = 10_000L,
                    updatedAtEpochMs = 10_000L,
                ),
            )
        }

        override fun scheduleSync() {
            if (database.inTransaction()) {
                scheduledInsideTransaction.set(true)
            }
            scheduleSyncCalls.incrementAndGet()
        }

        override suspend fun retryTransactionSync(wallet: Wallet, transactionId: Long): Boolean = false

        override suspend fun deleteSharedTransaction(
            wallet: Wallet,
            txId: Long,
            nowEpochMs: Long,
        ): Boolean = deleteSharedTransactionInTransaction(wallet, txId, nowEpochMs).also { deleted ->
            if (deleted) scheduleSync()
        }

        override suspend fun deleteSharedTransactionInTransaction(
            wallet: Wallet,
            txId: Long,
            nowEpochMs: Long,
        ): Boolean {
            if (!wallet.isShared) return false
            val entity = database.transactionDao().getById(txId) ?: return true
            val domainTx = transactionMapper.toDomain(entity)
            if (!SharedWalletPermissionGuard.canDeleteTransaction(wallet, domainTx, currentUserId = "owner-uid")) {
                throw SharedWalletPermissionDeniedException("Permission denied to delete $txId")
            }
            database.transactionDao().markSoftDeleted(
                id = txId,
                deletedAtEpochMs = nowEpochMs,
                updatedAtEpochMs = nowEpochMs,
                syncStatus = SyncStatus.PENDING.name,
            )
            val remoteWalletId = requireNotNull(wallet.remoteId)
            database.syncOutboxDao().upsert(
                SyncOutboxEntity(
                    operationId = "del-$txId-$nowEpochMs",
                    entityType = SyncOutboxEntity.ENTITY_TYPE_TRANSACTION,
                    entityId = txId.toString(),
                    walletRemoteId = remoteWalletId,
                    action = SyncOutboxEntity.ACTION_DELETE,
                    payloadJson = "{}",
                    createdAtEpochMs = nowEpochMs,
                    updatedAtEpochMs = nowEpochMs,
                ),
            )
            return true
        }
    }
}
