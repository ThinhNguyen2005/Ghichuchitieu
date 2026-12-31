package com.notepay.data.repository

import androidx.room.Room
import androidx.lifecycle.viewModelScope
import com.notepay.MainDispatcherRule
import com.notepay.feature.debt.management.DebtViewModel
import com.notepay.domain.usecase.debt.GetDebtsUseCase
import com.notepay.domain.usecase.debt.GetDebtSummaryUseCase
import com.notepay.domain.usecase.debt.DeleteDebtUseCase
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import org.junit.Rule
import com.google.common.truth.Truth.assertThat
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.LedgerAuthority
import com.notepay.data.local.ScopedTransactionAccess
import com.notepay.data.local.ScopedWalletAccess
import com.notepay.data.sync.OwnedOutboxQueue
import com.notepay.data.sync.SharedWalletSyncCoordinator
import kotlinx.coroutines.runBlocking
import com.notepay.data.local.entity.BillSplitEntity
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import com.notepay.data.mapper.BillSplitMapper
import com.notepay.data.mapper.DebtMapper
import com.notepay.data.mapper.TransactionMapper
import com.notepay.data.mapper.WalletMapper
import com.notepay.domain.model.ReconciledTransactionException
import com.notepay.domain.model.SharedDebtUnsupportedException
import com.notepay.domain.model.DebtRecoveryReadOnlyException
import kotlinx.coroutines.flow.first
import com.notepay.domain.model.Category
import com.notepay.domain.model.Debt
import com.notepay.domain.model.DebtPayment
import com.notepay.domain.model.DebtType
import com.notepay.domain.model.SharedWalletRole
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.model.Wallet
import com.notepay.domain.money.Money
import com.notepay.domain.shared.SharedTransactionSyncPort
import com.notepay.domain.usecase.DeleteTransactionUseCase
import com.notepay.domain.usecase.AddTransactionUseCase
import com.notepay.domain.usecase.billsplit.SettleBillSplitsUseCase
import com.notepay.domain.usecase.debt.CreateDebtUseCase
import com.notepay.domain.usecase.debt.RecordDebtPaymentUseCase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertFailsWith
import kotlin.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class DebtAndBillSplitAtomicityTest {
    @get:Rule val mainDispatcherRule = MainDispatcherRule()


    private lateinit var database: NotePayDatabase
    private lateinit var authority: LedgerAuthority
    private lateinit var syncPort: RecordingScopedSyncPort
    private val actorId = UUID.fromString("11111111-1111-4111-8111-111111111111")
    private lateinit var debtRepository: DebtRepositoryImpl
    private lateinit var billSplitRepository: BillSplitRepositoryImpl
    private lateinit var deleteTransactionUseCase: DeleteTransactionUseCase
    private lateinit var walletRepository: WalletRepositoryImpl
    private lateinit var addTransactionUseCase: AddTransactionUseCase
    private lateinit var createDebtUseCase: CreateDebtUseCase
    private lateinit var recordDebtPaymentUseCase: RecordDebtPaymentUseCase
    private lateinit var settleBillSplitsUseCase: SettleBillSplitsUseCase

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, NotePayDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(NotePayDatabase.LEDGER_CONTROL_CREATE_CALLBACK)
            .build()
        authority = LedgerAuthority(database, Dispatchers.IO)
        runBlocking { authority.open(authority.beginBoundary(), LedgerAuthority.VerifiedActor(actorId, "synthetic-room-test")) }
        val queue = OwnedOutboxQueue(database, authority, kotlinx.serialization.json.Json)
        val coordinator = SharedWalletSyncCoordinator(
            context = context, authority = authority, queue = queue,
            transactionMapper = TransactionMapper(), database = database,
        )
        syncPort = RecordingScopedSyncPort(database, authority, coordinator)
        val transactionRepository = TransactionRepositoryImpl(
            dao = ScopedTransactionAccess(database, authority, com.notepay.data.sync.OwnedOutboxQueue(database, authority, kotlinx.serialization.json.Json)),
            mapper = TransactionMapper(),
            database = database,
            categoryRepository = CategoryRepositoryImpl(context),
            context = context,
            dispatcher = Dispatchers.IO,
        )
        walletRepository = WalletRepositoryImpl(
            access = ScopedWalletAccess(database, authority),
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
            dao = com.notepay.data.local.ScopedDebtAccess(database, authority),
            mapper = DebtMapper(),
            walletMapper = WalletMapper(),
            sharedTransactionSyncPort = syncPort,
            context = context,
            ioDispatcher = Dispatchers.IO,
        )
        billSplitRepository = BillSplitRepositoryImpl(
            dao = com.notepay.data.local.ScopedBillSplitAccess(database, authority),
            mapper = BillSplitMapper(),
            database = database,
            dispatcher = Dispatchers.IO,
            authority = authority,
        )
        createDebtUseCase = CreateDebtUseCase(debtRepository, addTransactionUseCase, Dispatchers.IO)
        recordDebtPaymentUseCase = RecordDebtPaymentUseCase(debtRepository, addTransactionUseCase, Dispatchers.IO)
        settleBillSplitsUseCase = SettleBillSplitsUseCase(billSplitRepository)
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun createDebtAtomically_commitsPersonalDebtAndTransactionWithoutSync() = runTest {
        seedWallet(id = 2L, isShared = false)

        val result = createDebtUseCase(
            debt = sampleDebt(walletId = 2L),
            syncWithWallet = true,
            transactionNote = "Cho vay Lan",
        )

        assertThat(result.isSuccess).isTrue()
        assertThat(database.debtDao().getAllDebts()).hasSize(1)
        assertThat(database.transactionDao().getAll()).hasSize(1)
        val outbox = database.syncOutboxDao().getAll()
        assertThat(outbox).isEmpty()
        assertThat(syncPort.scheduleSyncCalls.get()).isEqualTo(0)
        assertThat(syncPort.scheduledInsideTransaction.get()).isFalse()
    }

    @Test
    fun createDebtAtomically_refusesSharedEvenBeforeTransactionCallback() = runTest {
        seedWallet(id = 2L, isShared = true, remoteId = "remote-w-2", role = SharedWalletRole.OWNER)

        val result = createDebtUseCase(
            debt = sampleDebt(walletId = 2L),
            syncWithWallet = true,
            transactionNote = "Cho vay Lan",
        )

        assertThat(result.isFailure).isTrue()
        assertThat(result.exceptionOrNull()).isInstanceOf(SharedDebtUnsupportedException::class.java)
        assertThat(database.debtDao().getAllDebts()).isEmpty()
        assertThat(database.transactionDao().getAll()).isEmpty()
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
        assertThat(syncPort.scheduleSyncCalls.get()).isEqualTo(0)
    }

    @Test
    fun createDebtAtomically_rollsBackLocalTxWhenDebtInsertFails() = runTest {
        seedWallet(id = 2L, isShared = false)
        database.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_debt BEFORE INSERT ON debts BEGIN SELECT RAISE(ABORT, 'forced debt insert failure'); END")
        val invalidDebt = sampleDebt(walletId = 2L)
        val tx = sampleTransaction(walletId = 2L, type = TransactionType.EXPENSE)

        var callbackReached = false
        val refusal = assertFailsWith<Exception> {
            debtRepository.createDebtAtomically(invalidDebt) {
                addTransactionUseCase.invokeInTransaction(tx)
                assertThat(database.transactionDao().getAll()).hasSize(1)
                callbackReached = true
            }
        }
        assertThat(callbackReached).isTrue()
        assertThat(refusal.message).contains("forced debt insert failure")

        assertThat(database.debtDao().getAllDebts()).isEmpty()
        assertThat(database.transactionDao().getAll()).isEmpty()
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
        assertThat(syncPort.scheduleSyncCalls.get()).isEqualTo(0)
    }

    @Test
    fun recordPaymentAtomically_commitsLocalPaymentAndSettlesDebt() = runTest {
        seedWallet(id = 2L, isShared = false)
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
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
        assertThat(syncPort.scheduleSyncCalls.get()).isEqualTo(0)
        assertThat(syncPort.scheduledInsideTransaction.get()).isFalse()
    }

    @Test
    fun recordPaymentAtomically_refusesLegacySharedDebtAfterMembershipDowngrade() = runTest {
        seedWallet(id = 2L, isShared = true, remoteId = "remote-w-2", role = SharedWalletRole.OWNER)
        val debtId = seedLegacyDebt(2L, 500_000_00L)
        // Seed the debt while authorized; exercise the payment after membership downgrade.
        seedWallet(id = 2L, isShared = true, remoteId = "remote-w-2", role = SharedWalletRole.VIEWER)
        val debt = sampleDebt(id = debtId, walletId = 2L, amountCents = 500_000_00L)
        val payment = samplePayment(debtId = debtId, walletId = 2L, amountCents = 500_000_00L)

        val result = recordDebtPaymentUseCase(
            debt = debt,
            payment = payment,
            syncWithWallet = true,
            transactionNote = "Thu no Lan",
        )

        assertThat(result.isFailure).isTrue()
        assertThat(result.exceptionOrNull()).isInstanceOf(DebtRecoveryReadOnlyException::class.java)
        assertThat(database.debtDao().getAllPayments()).isEmpty()
        assertThat(database.debtDao().getById(debtId)?.isSettled).isFalse()
        assertThat(database.transactionDao().getAll()).isEmpty()
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
        assertThat(syncPort.scheduleSyncCalls.get()).isEqualTo(0)
    }

    @Test
    fun recordPaymentAtomically_rollsBackLocalTxWhenPaymentInsertFails() = runTest {
        seedWallet(id = 2L, isShared = false)
        val debtId = debtRepository.upsertDebt(sampleDebt(walletId = 2L))
        database.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_payment BEFORE INSERT ON debt_payments BEGIN SELECT RAISE(ABORT, 'forced payment insert failure'); END")
        val invalidPayment = samplePayment(debtId = debtId, walletId = 2L, amountCents = 100_000_00L)
        val tx = sampleTransaction(walletId = 2L, type = TransactionType.INCOME)

        var callbackReached = false
        val refusal = assertFailsWith<Exception> {
            debtRepository.recordPaymentAtomically(invalidPayment) {
                addTransactionUseCase.invokeInTransaction(tx).also {
                    assertThat(database.transactionDao().getAll()).hasSize(1)
                    callbackReached = true
                }
            }
        }
        assertThat(callbackReached).isTrue()
        assertThat(refusal.message).contains("forced payment insert failure")

        assertThat(database.debtDao().getAllPayments()).isEmpty()
        assertThat(database.transactionDao().getAll()).isEmpty()
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
        assertThat(syncPort.scheduleSyncCalls.get()).isEqualTo(0)
    }

    @Test
    fun deletePayment_preservesLegacySharedPaymentAndOutboxReadOnly() = runTest {
        seedWallet(2L, true, "remote-w-2", SharedWalletRole.OWNER)
        val (debtId, paymentId, txId) = seedLegacyPayment(2L, 500_000_00L)
        val priorOutbox = database.syncOutboxDao().getAll()
        assertThat(priorOutbox).hasSize(1)
        assertFailsWith<DebtRecoveryReadOnlyException> { debtRepository.deletePayment(paymentId) }
        assertThat(database.debtDao().getPaymentById(paymentId)).isNotNull()
        assertThat(database.debtDao().getById(debtId)?.isSettled).isTrue()
        assertThat(database.transactionDao().getById(txId)?.deletedAtEpochMs).isNull()
        assertThat(database.syncOutboxDao().getAll()).containsExactlyElementsIn(priorOutbox)
        assertThat(syncPort.scheduleSyncCalls.get()).isEqualTo(0)
    }

    @Test
    fun deletePayment_hardDeletesPersonalTxAndUnsettlesDebt() = runTest {
        seedWallet(id = 1L, isShared = false)
        val debtId = debtRepository.upsertDebt(sampleDebt(walletId = 1L, amountCents = 300_000_00L))
        val paymentId = debtRepository.recordPaymentAtomically(
            samplePayment(debtId = debtId, walletId = 1L, amountCents = 300_000_00L),
        ) {
            addTransactionUseCase.invokeInTransaction(sampleTransaction(walletId = 1L, type = TransactionType.INCOME, amountCents = 300_000_00L))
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
    fun deleteDebt_refusesMixedScopeAndPreservesLegacyAccountGraph() = runTest {
        seedWallet(id = 1L, isShared = false)
        seedWallet(id = 2L, isShared = true, remoteId = "remote-w-2", role = SharedWalletRole.OWNER)
        val personalDebt = debtRepository.upsertDebt(sampleDebt(walletId = 1L, amountCents = 600_000_00L))
        val personalPayment = debtRepository.recordPaymentAtomically(
            samplePayment(debtId = personalDebt, walletId = 1L, amountCents = 200_000_00L),
        ) { addTransactionUseCase.invokeInTransaction(sampleTransaction(walletId = 1L, type = TransactionType.INCOME, amountCents = 200_000_00L)) }
        val personalTx = requireNotNull(database.debtDao().getPaymentById(personalPayment)?.transactionId)

        // Old mixed LOCAL/ACCOUNT payment graph is not a supported v15 write.
        assertFailsWith<IllegalArgumentException> {
            debtRepository.recordPaymentAtomically(
                samplePayment(debtId = personalDebt, walletId = 2L, amountCents = 400_000_00L),
            ) { addTransactionUseCase.invokeInTransaction(sampleTransaction(walletId = 2L, type = TransactionType.INCOME, amountCents = 400_000_00L)) }
        }
        assertThat(database.debtDao().getAllPayments()).hasSize(1)
        assertThat(database.transactionDao().getAll()).hasSize(1)
        assertThat(database.syncOutboxDao().getAll()).isEmpty()

        val (sharedDebt, sharedPayment, sharedTx) = seedLegacyPayment(2L, 400_000_00L)
        val priorOutbox = database.syncOutboxDao().getAll()
        debtRepository.deleteDebt(personalDebt)
        assertThat(database.debtDao().getById(personalDebt)).isNull()
        assertThat(database.transactionDao().getById(personalTx)).isNull()
        assertThat(database.debtDao().getById(sharedDebt)).isNotNull()
        assertFailsWith<DebtRecoveryReadOnlyException> { debtRepository.deleteDebt(sharedDebt) }
        assertThat(database.debtDao().getById(sharedDebt)).isNotNull()
        assertThat(database.debtDao().getAllPayments().map { it.id }).containsExactly(sharedPayment)
        assertThat(database.transactionDao().getById(sharedTx)?.deletedAtEpochMs).isNull()
        assertThat(database.syncOutboxDao().getAll()).containsExactlyElementsIn(priorOutbox)
        assertThat(syncPort.scheduleSyncCalls.get()).isEqualTo(0)
        assertThat(syncPort.scheduledInsideTransaction.get()).isFalse()
    }

    @Test
    fun deleteDebt_preservesAccountAndPersonalGraphsWhenLegacyAccountReadOnly() = runTest {
        seedWallet(id = 1L, isShared = false)
        seedWallet(id = 2L, isShared = true, remoteId = "remote-w-2", role = SharedWalletRole.OWNER)
        val personalDebt = debtRepository.upsertDebt(sampleDebt(walletId = 1L, amountCents = 200_000_00L))
        val personalPayment = debtRepository.recordPaymentAtomically(
            samplePayment(debtId = personalDebt, walletId = 1L, amountCents = 200_000_00L),
        ) { addTransactionUseCase.invokeInTransaction(sampleTransaction(walletId = 1L, type = TransactionType.INCOME, amountCents = 200_000_00L)) }
        val (sharedDebt, _, sharedTx) = seedLegacyPayment(2L, 400_000_00L)
        val personalTx = requireNotNull(database.debtDao().getPaymentById(personalPayment)?.transactionId)
        val priorOutbox = database.syncOutboxDao().getAll()
        seedWallet(id = 2L, isShared = true, remoteId = "remote-w-2", role = SharedWalletRole.VIEWER)

        assertFailsWith<DebtRecoveryReadOnlyException> { debtRepository.deleteDebt(sharedDebt) }

        assertThat(database.debtDao().getById(sharedDebt)).isNotNull()
        assertThat(database.debtDao().getById(personalDebt)).isNotNull()
        assertThat(database.debtDao().getAllPayments()).hasSize(2)
        assertThat(database.transactionDao().getById(personalTx)).isNotNull()
        assertThat(database.transactionDao().getById(sharedTx)?.deletedAtEpochMs).isNull()
        assertThat(database.syncOutboxDao().getAll()).containsExactlyElementsIn(priorOutbox)
        assertThat(syncPort.scheduleSyncCalls.get()).isEqualTo(0)
    }

    @Test
    fun linkedDebtPayment_refusesWrongAmountTypeWalletCurrencyAndRollsBackLocalTx() = runTest {
        seedWallet(2L, false)
        seedWallet(3L, false)
        seedWallet(4L, false, currencyCode = "USD")
        val debtId = debtRepository.upsertDebt(sampleDebt(walletId = 2L))
        val payment = samplePayment(debtId, 2L, 500_000_00L)
        val valid = sampleTransaction(2L, TransactionType.INCOME, 500_000_00L)
        val cases = listOf(
            payment to valid.copy(amount = Money(499_999_99L)),
            payment to valid.copy(type = TransactionType.EXPENSE),
            payment to valid.copy(walletId = 3L),
            payment.copy(walletId = 4L) to valid.copy(walletId = 4L),
        )
        for ((candidate, transaction) in cases) {
            assertFailsWith<IllegalArgumentException> {
                debtRepository.recordPaymentAtomically(candidate) {
                    val id = addTransactionUseCase.invokeInTransaction(transaction)
                    assertThat(database.syncOutboxDao().getAll()).isEmpty()
                    id
                }
            }
            assertThat(database.debtDao().getAllPayments()).isEmpty()
            assertThat(database.transactionDao().getAll()).isEmpty()
            assertThat(database.syncOutboxDao().getAll()).isEmpty()
            assertThat(database.debtDao().getById(debtId)?.isSettled).isFalse()
        }
        // Valid repayment into another wallet of the same scope/currency.
        val positive = debtRepository.recordPaymentAtomically(payment.copy(walletId = 3L)) {
            addTransactionUseCase.invokeInTransaction(valid.copy(walletId = 3L))
        }
        assertThat(database.debtDao().getPaymentById(positive)?.walletId).isEqualTo(3L)
        assertThat(database.debtDao().getById(debtId)?.isSettled).isTrue()
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
        assertThat(syncPort.scheduleSyncCalls.get()).isEqualTo(0)
    }

    @Test
    fun linkedDebtPayment_rejectsReuseTransferAndTombstoneAndPreservesBorrowDirection() = runTest {
        seedWallet(1L, false)
        val debtId = debtRepository.upsertDebt(sampleDebt(walletId = 1L).copy(type = DebtType.BORROW))
        val another = debtRepository.upsertDebt(sampleDebt(walletId = 1L).copy(type = DebtType.BORROW))
        val payment = samplePayment(debtId, 1L, 500_000_00L)
        val valid = sampleTransaction(1L, TransactionType.EXPENSE, 500_000_00L)
        val badIds = listOf(
            database.transactionDao().upsert(TransactionMapper().toEntity(valid).copy(
                scopeKey = "LOCAL", isInternalTransfer = true, transferGroupId = "synthetic-group",
            )),
            database.transactionDao().upsert(TransactionMapper().toEntity(valid).copy(
                scopeKey = "LOCAL", deletedAtEpochMs = 25_000L,
            )),
        )
        for (id in badIds) {
            assertFailsWith<IllegalArgumentException> {
                debtRepository.recordPayment(payment.copy(transactionId = id))
            }
        }
        assertThat(database.debtDao().getAllPayments()).isEmpty()
        val paymentId = debtRepository.recordPaymentAtomically(payment) {
            addTransactionUseCase.invokeInTransaction(valid)
        }
        val linkedId = requireNotNull(database.debtDao().getPaymentById(paymentId)?.transactionId)
        assertFailsWith<IllegalArgumentException> {
            debtRepository.recordPayment(payment.copy(debtId = another, transactionId = linkedId))
        }
        val original = requireNotNull(database.transactionDao().getById(linkedId))
        assertThat(addTransactionUseCase(valid.copy(id = linkedId, amount = Money(1L))).isFailure).isTrue()
        assertThat(database.transactionDao().getById(linkedId)).isEqualTo(original)
        assertThat(database.debtDao().getAllPayments()).hasSize(1)
        assertThat(database.debtDao().getById(another)?.isSettled).isFalse()
        assertThat(database.debtDao().getById(debtId)?.isSettled).isTrue()
    }

    @Test
    fun linkedDebtPayment_neverReusesSplitExpenseOrDeletesCorruptLegacyLink() = runTest {
        seedWallet(1L, false)
        val debtId = debtRepository.upsertDebt(sampleDebt(walletId = 1L).copy(type = DebtType.BORROW))
        val payment = samplePayment(debtId, 1L, 100_000_00L)
        val txId = addTransactionUseCase(sampleTransaction(1L, TransactionType.EXPENSE)).getOrThrow()
        seedSplit(501L, txId, isPaid = false, paidAt = null)
        assertFailsWith<IllegalArgumentException> {
            debtRepository.recordPayment(payment.copy(transactionId = txId))
        }
        assertThat(database.debtDao().getAllPayments()).isEmpty()
        val legacy = com.notepay.data.local.entity.DebtPaymentEntity(
            scopeKey = "LOCAL", debtId = debtId, amountCents = 1L, walletId = 1L,
            paidAt = 1_000L, transactionId = txId,
        )
        val legacyId = database.debtDao().insertPayment(legacy)
        val original = database.transactionDao().getById(txId)
        assertFailsWith<IllegalArgumentException> { debtRepository.deletePayment(legacyId) }
        assertThat(database.debtDao().getPaymentById(legacyId)).isEqualTo(legacy.copy(id = legacyId))
        assertThat(database.transactionDao().getById(txId)).isEqualTo(original)
        assertThat(database.billSplitDao().getById(501L)).isNotNull()
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
    }

    @Test
    fun settleSplitsAtomically_settlesUnpaidSplitsOnceAndIsIdempotentOnRepeat() = runTest {
        seedWallet(id = 1L, isShared = false)
        val parentTxId = database.transactionDao().upsert(
            TransactionEntity(
                scopeKey = "LOCAL",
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
                scopeKey = "LOCAL",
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
                scopeKey = "LOCAL",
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
                scopeKey = "LOCAL",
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
        val paidAt = Instant.fromEpochMilliseconds(30_000L)
        val outcome = settleBillSplitsUseCase.settleWithReconciliation(listOf(1L, 2L), incomeId, paidAt).getOrThrow()
        assertThat(outcome).isEqualTo(com.notepay.domain.model.BillSplitSettlementResult.IncomeAlreadyUsed)
        assertThat(database.billSplitDao().getById(1L)?.isPaid).isFalse()
        assertThat(database.billSplitDao().getById(2L)?.isPaid).isFalse()
        assertThat(database.billSplitDao().countByReconciliationTxId(incomeId)).isEqualTo(0)
        assertThat(database.debtDao().getPaymentById(paymentId)?.transactionId).isEqualTo(incomeId)
        assertThat(database.debtDao().getById(debtId)?.isSettled).isTrue()
        // Explicit synthetic legacy dual-link fixture: new repository writes
        // cannot create it; deletion must still preserve pre-existing history.
        for (splitId in listOf(1L, 2L)) {
            assertThat(database.billSplitDao().markAsPaidWithReconciliation(
                splitId, paidAt.toEpochMilliseconds(), incomeId,
            )).isEqualTo(1)
        }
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
        assertFailsWith<IllegalArgumentException> {
            billSplitRepository.upsert(com.notepay.domain.model.BillSplit(
                transactionId = expenseId, debtorName = "Blocked new split", amount = Money(50_000_00L),
                memoCode = "blocked-new-split",
            ))
        }
        assertThat(database.billSplitDao().getAll()).isEmpty()
        assertThat(database.debtDao().getPaymentById(paymentId)?.transactionId).isEqualTo(expenseId)
        // Raw fixture models a legacy dual relationship, never a permitted new split.
        seedSplit(1L, expenseId, false, null)
        seedSplit(2L, expenseId, false, null)
        seedSplit(3L, otherExpenseId, false, null)
        seedSplit(4L, otherExpenseId, false, null)
        val paidAt = Instant.fromEpochMilliseconds(30_000L)
        val oldSplits = database.billSplitDao().getAll()
        assertThat(settleBillSplitsUseCase.settleWithReconciliation(listOf(1L, 2L), incomeId, paidAt).getOrThrow())
            .isEqualTo(com.notepay.domain.model.BillSplitSettlementResult.InvalidIncomeTransaction)
        assertThat(settleBillSplitsUseCase(listOf(1L, 2L), paidAt).isFailure).isTrue()
        assertThat(database.billSplitDao().getAll()).containsExactlyElementsIn(oldSplits)
        assertThat(database.debtDao().getPaymentById(paymentId)?.transactionId).isEqualTo(expenseId)
        // Only the synthetic legacy fixture acquires the pre-existing double link.
        for (splitId in listOf(1L, 2L)) {
            assertThat(database.billSplitDao().markAsPaidWithReconciliation(
                splitId, paidAt.toEpochMilliseconds(), incomeId,
            )).isEqualTo(1)
        }
        assertFailsWith<ReconciledTransactionException> { debtRepository.deletePayment(paymentId) }
        assertFailsWith<ReconciledTransactionException> { debtRepository.deleteDebt(debtId) }
        assertThat(database.debtDao().getPaymentById(paymentId)?.transactionId).isEqualTo(expenseId)
        assertThat(database.transactionDao().getById(expenseId)).isNotNull()
        assertThat(database.billSplitDao().countByReconciliationTxId(incomeId)).isEqualTo(2)
        assertThat(settleBillSplitsUseCase.settleWithReconciliation(listOf(3L, 4L), incomeId, paidAt).getOrThrow())
            .isEqualTo(com.notepay.domain.model.BillSplitSettlementResult.IncomeAlreadyUsed)
        assertThat(database.billSplitDao().getById(3L)?.isPaid).isFalse()
        assertThat(database.billSplitDao().getById(4L)?.isPaid).isFalse()
        val legitimateIncome = addTransactionUseCase(sampleTransaction(1L, TransactionType.INCOME)).getOrThrow()
        assertThat(settleBillSplitsUseCase.settleWithReconciliation(
            listOf(3L, 4L), legitimateIncome, paidAt,
        ).getOrThrow()).isEqualTo(com.notepay.domain.model.BillSplitSettlementResult.Settled(2, true))
        assertThat(database.billSplitDao().countByReconciliationTxId(incomeId)).isEqualTo(2)
        assertThat(database.billSplitDao().countByReconciliationTxId(legitimateIncome)).isEqualTo(2)
        assertThat(database.debtDao().getPaymentById(paymentId)?.transactionId).isEqualTo(expenseId)
    }

    @Test
    fun reconciliationRejectsSharedAndPreviouslyRemoteWalletsButLocalManualStillWorks() = runTest {
        seedWallet(1L, false)
        seedWallet(2L, true, "shared-2", SharedWalletRole.OWNER)
        seedWallet(3L, false, "demoted-3")
        val localExpense = addTransactionUseCase(sampleTransaction(1L, TransactionType.EXPENSE)).getOrThrow()
        val localIncome = addTransactionUseCase(sampleTransaction(1L, TransactionType.INCOME)).getOrThrow()
        val sharedExpense = addTransactionUseCase(sampleTransaction(2L, TransactionType.EXPENSE)).getOrThrow()
        val sharedIncome = addTransactionUseCase(sampleTransaction(2L, TransactionType.INCOME)).getOrThrow()
        // Prior remote wallet without proven current ownership is preserved, not relabeled as LOCAL.
        assertThat(addTransactionUseCase(sampleTransaction(3L, TransactionType.INCOME)).isFailure).isTrue()
        val demotedIncome = database.transactionDao().upsert(TransactionEntity(
            scopeKey = "QUARANTINE", amountCents = 100_000_00L, type = "INCOME",
            category = Category.OTHER.id, note = "Unknown legacy owner", occurredAt = 10_000L,
            walletId = 3L, createdAt = 10_000L, syncStatus = "SYNCED", remoteId = "old-income",
        ))
        seedSplit(1L, localExpense, false, null)
        seedSplit(2L, localExpense, false, null)
        seedSplit(3L, sharedExpense, false, null)
        seedSplit(4L, sharedExpense, false, null)
        val paidAt = Instant.fromEpochMilliseconds(30_000L)
        for (incomeId in listOf(sharedIncome, demotedIncome)) {
            val result = settleBillSplitsUseCase.settleWithReconciliation(listOf(1L, 2L), incomeId, paidAt).getOrThrow()
            // Invalid/hidden income deliberately does not reveal another owner.
            assertThat(result).isEqualTo(com.notepay.domain.model.BillSplitSettlementResult.InvalidIncomeTransaction)
            assertThat(database.billSplitDao().getById(1L)?.isPaid).isFalse()
        }
        val hidden = settleBillSplitsUseCase.settleWithReconciliation(listOf(3L, 4L), localIncome, paidAt).getOrThrow()
        assertThat(hidden).isEqualTo(com.notepay.domain.model.BillSplitSettlementResult.NothingSettled)
        val hiddenManual = settleBillSplitsUseCase.settleWithReconciliation(listOf(3L, 4L), null, paidAt).getOrThrow()
        assertThat(hiddenManual).isEqualTo(com.notepay.domain.model.BillSplitSettlementResult.NothingSettled)
        assertThat(database.billSplitDao().getById(3L)?.isPaid).isFalse()
        assertThat(database.billSplitDao().getById(4L)?.isPaid).isFalse()
        val manual = settleBillSplitsUseCase.settleWithReconciliation(listOf(1L, 2L), null, paidAt).getOrThrow()
        assertThat(manual).isEqualTo(com.notepay.domain.model.BillSplitSettlementResult.Settled(2, false))
        assertThat(database.billSplitDao().getById(1L)?.reconciliationTxId).isNull()
        assertThat(database.transactionDao().getById(demotedIncome)?.scopeKey).isEqualTo("QUARANTINE")
    }

    @Test
    fun settleSplitsWithReconciliation_reportsPartialForManualAndRejectsPartialForReconciliation() = runTest {
        seedWallet(id = 1L, isShared = false)
        val parentTxId = database.transactionDao().upsert(
            TransactionEntity(
                scopeKey = "LOCAL",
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
                scopeKey = "LOCAL",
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
    fun recoveryRecordsOnlyExposeVerifiedWalletScopeAndKeepAllRawRows() = runTest {
        seedWallet(1L, false)
        seedWallet(2L, true, "remote-w-2", SharedWalletRole.OWNER)
        val local = debtRepository.upsertDebt(sampleDebt(walletId = 1L))
        val (account, payment, tx) = seedLegacyPayment(2L, 500_000_00L)
        val unknown = database.debtDao().insertDebt(
            DebtMapper().toEntityDebt(sampleDebt(walletId = null)).copy(scopeKey = "QUARANTINE"),
        )
        assertThat(debtRepository.observeAll().first().map { it.debt.id }).containsExactly(local)
        assertThat(debtRepository.observeRecovery().first().map { it.debtId }).containsExactly(account)
        assertThat(debtRepository.observeRecovery().first().single().recordedPaymentCount).isEqualTo(1L)
        val before = database.syncOutboxDao().getAll()
        val other = UUID.fromString("22222222-2222-4222-8222-222222222222")
        authority.open(authority.beginBoundary(), LedgerAuthority.VerifiedActor(other, "synthetic-other"))
        assertThat(debtRepository.observeRecovery().first()).isEmpty()
        assertThat(debtRepository.observeAll().first().map { it.debt.id }).containsExactly(local)
        assertFailsWith<DebtRecoveryReadOnlyException> { debtRepository.deleteDebt(account) }
        authority.open(authority.beginBoundary())
        assertThat(debtRepository.observeRecovery().first()).isEmpty()
        authority.open(authority.beginBoundary(), LedgerAuthority.VerifiedActor(actorId, "synthetic-return"))
        assertThat(debtRepository.observeRecovery().first().map { it.debtId }).containsExactly(account)
        val owner = requireNotNull(authority.permit.value)
        com.notepay.data.sync.OwnedSharedLedger(database, authority, WalletMapper())
            .commitMemberships(owner, emptyList())
        assertThat(debtRepository.observeRecovery().first()).isEmpty()
        assertThat(database.debtDao().getById(account)).isNotNull()
        assertThat(database.debtDao().getById(unknown)).isNotNull()
        assertThat(database.debtDao().getPaymentById(payment)?.transactionId).isEqualTo(tx)
        assertThat(database.syncOutboxDao().getAll()).containsExactlyElementsIn(before)
    }

    @Test
    fun openDebtRouteClearsRecoveryOnActorBoundaryAndNeverReplaysOnResubscribe() = runTest {
        seedWallet(1L, false)
        seedWallet(2L, true, "remote-w-2", SharedWalletRole.OWNER)
        val local = debtRepository.upsertDebt(sampleDebt(walletId = 1L))
        val (historical, _, _) = seedLegacyPayment(2L, 500_000_00L)
        val vm = DebtViewModel(
            getDebtsUseCase = GetDebtsUseCase(debtRepository),
            getDebtSummaryUseCase = GetDebtSummaryUseCase(debtRepository),
            createDebtUseCase = createDebtUseCase,
            recordDebtPaymentUseCase = recordDebtPaymentUseCase,
            deleteDebtUseCase = DeleteDebtUseCase(debtRepository, Dispatchers.IO),
            debtRepository = debtRepository,
            walletRepository = walletRepository,
            context = RuntimeEnvironment.getApplication(),
            ledgerAuthority = authority,
        )
        val subscription = backgroundScope.launch { vm.uiState.collect {} }
        try {
            withContext(Dispatchers.IO) {
                withTimeout(10_000L) { vm.uiState.first { it.recoveryRecords.any { row -> row.debtId == historical } } }
            }
            assertThat(vm.uiState.value.debts.map { it.debt.id }).containsExactly(local)
            val other = UUID.fromString("22222222-2222-4222-8222-222222222222")
            authority.open(authority.beginBoundary(), LedgerAuthority.VerifiedActor(other, "synthetic-route-b"))
            withContext(Dispatchers.IO) {
                withTimeout(10_000L) { vm.uiState.first { it.isLoading && it.recoveryRecords.isEmpty() && it.debts.isEmpty() } }
            }
            assertThat(vm.isRouteCurrent()).isFalse()
            subscription.cancelAndJoin()
            // Resume after logout while the old route VM continues to exist.
            authority.open(authority.beginBoundary())
            assertThat(vm.uiState.first().recoveryRecords).isEmpty()
            assertThat(vm.uiState.first().debts).isEmpty()
            assertThat(vm.uiState.first().reviewMetadata).isNull()
            assertThat(vm.isRouteCurrent()).isFalse()
        } finally {
            subscription.cancel()
            vm.viewModelScope.cancel()
        }
    }

    private suspend fun seedLegacyDebt(walletId: Long, amount: Long): Long =
        database.debtDao().insertDebt(
            DebtMapper().toEntityDebt(sampleDebt(walletId = walletId, amountCents = amount))
                .copy(scopeKey = "ACCOUNT:$actorId"),
        )

    private suspend fun seedLegacyPayment(walletId: Long, amount: Long): Triple<Long, Long, Long> {
        val debtId = seedLegacyDebt(walletId, amount)
        val txId = authority.transact(requireNotNull(authority.permit.value)) {
            addTransactionUseCase.invokeInTransaction(sampleTransaction(walletId, TransactionType.INCOME, amount))
        }
        val paymentId = database.debtDao().insertPayment(
            DebtMapper().toEntityPayment(samplePayment(debtId, walletId, amount))
                .copy(scopeKey = "ACCOUNT:$actorId", transactionId = txId),
        )
        database.debtDao().updateDebt(requireNotNull(database.debtDao().getById(debtId)).copy(isSettled = true))
        return Triple(debtId, paymentId, txId)
    }

    private suspend fun seedWallet(
        id: Long,
        isShared: Boolean,
        remoteId: String? = null,
        role: SharedWalletRole? = null,
        currencyCode: String = "VND",
    ) {
        database.walletDao().upsert(
            WalletEntity(
                scopeKey = when {
                    isShared -> "ACCOUNT:$actorId"
                    remoteId != null -> "QUARANTINE"
                    else -> "LOCAL"
                },
                id = id,
                name = if (isShared) "Shared Wallet $id" else "Personal Wallet $id",
                initialBalanceCents = 0L,
                iconKey = "wallet",
                colorKey = "primary",
                createdAt = 1_000L,
                currencyCode = currencyCode,
                isShared = isShared,
                remoteId = remoteId,
                sharedRole = role?.name,
                syncStatus = if (remoteId != null) "SYNCED" else "LOCAL_ONLY",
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
                scopeKey = requireNotNull(database.transactionDao().getById(transactionId)).scopeKey,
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
        amountCents: Long = 100_000_00L,
    ) = Transaction(
        id = 0L,
        amount = Money(amountCents),
        type = type,
        category = if (type == TransactionType.EXPENSE) Category.BILL else Category.INCOME_OTHER,
        note = "Debt sync tx",
        occurredAt = Instant.fromEpochMilliseconds(10_000L),
        walletId = walletId,
        createdAt = Instant.fromEpochMilliseconds(10_000L),
    )

    /**
     * Real scoped coordinator performs prepare/enqueue/delete and exact Room
     * mutations. The worker scheduling boundary is recorded instead of starting
     * a hosted network call for synthetic test principals.
     */
    private class RecordingScopedSyncPort(
        private val database: NotePayDatabase,
        private val authority: LedgerAuthority,
        private val coordinator: SharedWalletSyncCoordinator,
    ) : SharedTransactionSyncPort by coordinator {
        val scheduleSyncCalls = AtomicInteger(0)
        val scheduledInsideTransaction = AtomicBoolean(false)

        override suspend fun saveSharedTransaction(wallet: Wallet, write: suspend () -> Long): Long {
            val permit = requireNotNull(authority.permit.value)
            val id = authority.transact(permit) {
                write().also { coordinator.enqueueSharedTransactionInTransaction(wallet, it) }
            }
            scheduleSync()
            return id
        }

        override fun scheduleSync() {
            if (database.inTransaction()) scheduledInsideTransaction.set(true)
            scheduleSyncCalls.incrementAndGet()
        }
    }
}
