package com.notepay.service

import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.LedgerAuthority
import com.notepay.data.local.ScopedBillSplitAccess
import com.notepay.data.local.ScopedTransactionAccess
import com.notepay.data.local.ScopedWalletAccess
import com.notepay.data.sync.OwnedOutboxQueue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import com.notepay.data.local.entity.BillSplitEntity
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import com.notepay.data.mapper.BillSplitMapper
import com.notepay.data.mapper.TransactionMapper
import com.notepay.data.mapper.WalletMapper
import com.notepay.data.repository.BillSplitRepositoryImpl
import com.notepay.data.repository.CategoryRepositoryImpl
import com.notepay.data.repository.TransactionRepositoryImpl
import com.notepay.data.repository.WalletRepositoryImpl
import com.notepay.domain.model.Category
import com.notepay.domain.model.SharedWalletRole
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.money.Money
import com.notepay.domain.shared.SharedTransactionSyncPort
import com.notepay.domain.usecase.AddTransactionUseCase
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertFailsWith
import kotlin.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class AutoCaptureIntegrityRoomTest {
    private lateinit var database: NotePayDatabase
    private lateinit var billSplitRepository: BillSplitRepositoryImpl
    private lateinit var transactionRepository: TransactionRepositoryImpl
    private lateinit var walletRepository: WalletRepositoryImpl
    private lateinit var addTransaction: AddTransactionUseCase

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, NotePayDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(NotePayDatabase.LEDGER_CONTROL_CREATE_CALLBACK)
            .build()
        val authority=LedgerAuthority(database,Dispatchers.IO)
        runBlocking { authority.open(authority.beginBoundary()) }
        billSplitRepository = BillSplitRepositoryImpl(
            dao = ScopedBillSplitAccess(database,authority),
            mapper = BillSplitMapper(),
            database = database,
            dispatcher = Dispatchers.IO,
            authority = authority,
        )
        transactionRepository = TransactionRepositoryImpl(
            dao = ScopedTransactionAccess(database,authority,OwnedOutboxQueue(database,authority,Json)),
            mapper = TransactionMapper(),
            database = database,
            categoryRepository = CategoryRepositoryImpl(context),
            context = context,
            dispatcher = Dispatchers.IO,
        )
        walletRepository = WalletRepositoryImpl(
            access = ScopedWalletAccess(database,authority),
            mapper = WalletMapper(),
            dispatcher = Dispatchers.IO,
        )
        addTransaction = AddTransactionUseCase(
            transactionRepo = transactionRepository,
            walletRepo = walletRepository,
            dispatcher = Dispatchers.IO,
        )
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun markSplitsPaidAtomically_commitsSplitsAndIncomeTransactionTogether() = runTest {
        seedWallet(id = 1L, name = "TPBank")
        seedWallet(id = 2L, name = "VCB")
        val parentTxId = seedExpenseTransaction(walletId = 1L, amountCents = 90_000_00L)
        seedSplit(id = 10L, transactionId = parentTxId, amountCents = 40_000_00L, isPaid = false)
        seedSplit(id = 20L, transactionId = parentTxId, amountCents = 50_000_00L, isPaid = false)

        val paidAt = Instant.fromEpochMilliseconds(20_000L)
        val refundTx = Transaction(
            id = 0L,
            amount = Money(90_000_00L),
            type = TransactionType.INCOME,
            category = Category.FOOD,
            note = "Ban A repaid 2 splits (NP BAN A)",
            occurredAt = paidAt,
            walletId = 2L,
            isAutoCapture = true,
        )

        val savedTxId = billSplitRepository.markSplitsPaidAtomically(
            splitIds = listOf(10L, 20L),
            paidAt = paidAt,
        ) {
            addTransaction.invokeInTransaction(refundTx)
        }

        assertThat(savedTxId).isNotNull()
        assertThat(database.billSplitDao().getById(10L)?.isPaid).isTrue()
        assertThat(database.billSplitDao().getById(10L)?.paidAt).isEqualTo(20_000L)
        assertThat(database.billSplitDao().getById(20L)?.isPaid).isTrue()
        assertThat(database.billSplitDao().getById(20L)?.paidAt).isEqualTo(20_000L)

        val savedRefund = database.transactionDao().getById(requireNotNull(savedTxId))
        assertThat(savedRefund?.walletId).isEqualTo(2L)
        assertThat(savedRefund?.type).isEqualTo(TransactionType.INCOME.name)
        assertThat(savedRefund?.amountCents).isEqualTo(90_000_00L)

        val parentAfter = database.transactionDao().getById(parentTxId)
        assertThat(parentAfter?.amountCents).isEqualTo(90_000_00L)
        assertThat(parentAfter?.walletId).isEqualTo(1L)
    }

    @Test
    fun markSplitsPaidAtomically_rollsBackAllSplitsWhenOneSplitIsAlreadyPaid() = runTest {
        seedWallet(id = 1L, name = "TPBank")
        val parentTxId = seedExpenseTransaction(walletId = 1L, amountCents = 90_000_00L)
        seedSplit(id = 10L, transactionId = parentTxId, amountCents = 40_000_00L, isPaid = false)
        seedSplit(
            id = 20L,
            transactionId = parentTxId,
            amountCents = 50_000_00L,
            isPaid = true,
            paidAt = 5_000L,
        )

        var onMarkedPaidCalled = false
        val savedTxId = billSplitRepository.markSplitsPaidAtomically(
            splitIds = listOf(10L, 20L),
            paidAt = Instant.fromEpochMilliseconds(20_000L),
        ) {
            onMarkedPaidCalled = true
            999L
        }

        assertThat(savedTxId).isNull()
        assertThat(onMarkedPaidCalled).isFalse()

        val split10 = database.billSplitDao().getById(10L)
        val split20 = database.billSplitDao().getById(20L)
        assertThat(split10?.isPaid).isFalse()
        assertThat(split10?.paidAt).isNull()
        assertThat(split20?.isPaid).isTrue()
        assertThat(split20?.paidAt).isEqualTo(5_000L)
        assertThat(database.transactionDao().getAll()).hasSize(1)
    }

    @Test
    fun markSplitsPaidAtomically_rollsBackSplitsWhenOnMarkedPaidThrows() = runTest {
        seedWallet(id = 1L, name = "TPBank")
        val parentTxId = seedExpenseTransaction(walletId = 1L, amountCents = 90_000_00L)
        seedSplit(id = 10L, transactionId = parentTxId, amountCents = 40_000_00L, isPaid = false)
        seedSplit(id = 20L, transactionId = parentTxId, amountCents = 50_000_00L, isPaid = false)

        assertFailsWith<IllegalStateException> {
            billSplitRepository.markSplitsPaidAtomically(
                splitIds = listOf(10L, 20L),
                paidAt = Instant.fromEpochMilliseconds(20_000L),
            ) {
                error("simulated DB failure")
            }
        }

        assertThat(database.billSplitDao().getById(10L)?.isPaid).isFalse()
        assertThat(database.billSplitDao().getById(10L)?.paidAt).isNull()
        assertThat(database.billSplitDao().getById(20L)?.isPaid).isFalse()
        assertThat(database.billSplitDao().getById(20L)?.paidAt).isNull()
        assertThat(database.transactionDao().getAll()).hasSize(1)
    }

    @Test
    fun markSplitsPaidAtomically_rollsBackSplitsAndTransactionWhenSharedOutboxEnqueueFails() = runTest {
        seedWallet(id = 1L, name = "TPBank")
        seedWallet(
            id = 2L,
            name = "Shared Wallet",
            isShared = true,
            remoteId = "remote-wallet-2",
            sharedRole = SharedWalletRole.OWNER.name,
        )
        val parentTxId = seedExpenseTransaction(walletId = 1L, amountCents = 50_000_00L)
        seedSplit(id = 10L, transactionId = parentTxId, amountCents = 25_000_00L, isPaid = false)

        val syncPort = mockk<SharedTransactionSyncPort>(relaxed = true)
        every { syncPort.prepareTransactionForUpsert(any(), any(), isNull(), any()) } answers { secondArg() }
        coEvery { syncPort.enqueueSharedTransactionInTransaction(any(), any()) } throws
            IllegalStateException("outbox failure")

        val sharedAddTransaction = AddTransactionUseCase(
            transactionRepo = transactionRepository,
            walletRepo = walletRepository,
            dispatcher = Dispatchers.IO,
            sharedWalletCoordinator = syncPort,
        )
        val refundTx = Transaction(
            id = 0L,
            amount = Money(25_000_00L),
            type = TransactionType.INCOME,
            category = Category.FOOD,
            note = "Ban A repaid (NP15 BAN A)",
            occurredAt = Instant.fromEpochMilliseconds(20_000L),
            walletId = 2L,
            isAutoCapture = true,
        )

        assertFailsWith<IllegalStateException> {
            billSplitRepository.markSplitsPaidAtomically(
                splitIds = listOf(10L),
                paidAt = Instant.fromEpochMilliseconds(20_000L),
            ) {
                sharedAddTransaction.invokeInTransaction(refundTx)
            }
        }

        assertThat(database.billSplitDao().getById(10L)?.isPaid).isFalse()
        assertThat(database.billSplitDao().getById(10L)?.paidAt).isNull()
        assertThat(database.transactionDao().getAll()).hasSize(1)
        verify(exactly = 0) { syncPort.scheduleSync() }
    }

    @Test
    fun invokeInTransaction_enqueuesSharedSyncWithoutSchedulingUntilAfterCommit() = runTest {
        seedWallet(
            id = 2L,
            name = "Shared Wallet",
            isShared = true,
            remoteId = "remote-wallet-2",
            sharedRole = SharedWalletRole.OWNER.name,
        )
        val parentTxId = seedExpenseTransaction(walletId = 2L, amountCents = 50_000_00L)
        seedSplit(id = 10L, transactionId = parentTxId, amountCents = 25_000_00L, isPaid = false)

        val syncPort = mockk<SharedTransactionSyncPort>(relaxed = true)
        every { syncPort.prepareTransactionForUpsert(any(), any(), isNull(), any()) } answers { secondArg() }
        coEvery { syncPort.enqueueSharedTransactionInTransaction(any(), any()) } just Runs

        val sharedAddTransaction = AddTransactionUseCase(
            transactionRepo = transactionRepository,
            walletRepo = walletRepository,
            dispatcher = Dispatchers.IO,
            sharedWalletCoordinator = syncPort,
        )
        val refundTx = Transaction(
            id = 0L,
            amount = Money(25_000_00L),
            type = TransactionType.INCOME,
            category = Category.FOOD,
            note = "Ban A repaid (NP15 BAN A)",
            occurredAt = Instant.fromEpochMilliseconds(20_000L),
            walletId = 2L,
            isAutoCapture = true,
        )

        val savedId = billSplitRepository.markSplitsPaidAtomically(
            splitIds = listOf(10L),
            paidAt = Instant.fromEpochMilliseconds(20_000L),
        ) {
            sharedAddTransaction.invokeInTransaction(refundTx)
        }

        assertThat(savedId).isNotNull()
        coVerify(exactly = 1) { syncPort.enqueueSharedTransactionInTransaction(any(), requireNotNull(savedId)) }
        verify(exactly = 0) { syncPort.scheduleSync() }

        val sharedWallet = requireNotNull(walletRepository.getById(2L))
        sharedAddTransaction.scheduleSharedSyncIfNeeded(sharedWallet)
        verify(exactly = 1) { syncPort.scheduleSync() }
    }

    @Test
    fun linkAsInternalTransferPair_atomicallyLinksExistingAndCounterInRoom() = runTest {
        seedWallet(id = 1L, name = "TPBank")
        seedWallet(id = 2L, name = "VCB")
        val existingId = seedExpenseTransaction(walletId = 1L, amountCents = 50_000_00L)
        val counterTx = Transaction(
            id = 0L,
            amount = Money(50_000_00L),
            type = TransactionType.INCOME,
            category = Category.OTHER,
            note = "Nhan tien tu TPBank",
            occurredAt = Instant.fromEpochMilliseconds(2_000L),
            walletId = 2L,
            isAutoCapture = true,
            isInternalTransfer = false,
            transferGroupId = null,
        )

        val result = transactionRepository.linkAsInternalTransferPair(existingId, counterTx)

        assertThat(result.isSuccess).isTrue()
        val (linkedExistingId, counterId) = result.getOrThrow()
        assertThat(linkedExistingId).isEqualTo(existingId)
        val existingAfter = database.transactionDao().getById(linkedExistingId)
        val counterAfter = database.transactionDao().getById(counterId)
        assertThat(existingAfter?.isInternalTransfer).isTrue()
        assertThat(counterAfter?.isInternalTransfer).isTrue()
        assertThat(existingAfter?.transferGroupId).isNotNull()
        assertThat(existingAfter?.transferGroupId).isEqualTo(counterAfter?.transferGroupId)
    }

    private suspend fun seedWallet(
        id: Long,
        name: String,
        isShared: Boolean = false,
        remoteId: String? = null,
        sharedRole: String? = null,
    ) {
        database.walletDao().upsert(
            WalletEntity(
                id = id,
                name = name,
                initialBalanceCents = 0L,
                iconKey = "bank",
                colorKey = "primary",
                createdAt = 1_000L,
                isShared = isShared,
                scopeKey = if (isShared) "QUARANTINE" else "LOCAL",
                remoteId = remoteId,
                sharedRole = sharedRole,
            ),
        )
    }

    private suspend fun seedExpenseTransaction(walletId: Long, amountCents: Long): Long =
        database.transactionDao().upsert(
            TransactionEntity(
                scopeKey = "LOCAL",
                amountCents = amountCents,
                type = TransactionType.EXPENSE.name,
                category = Category.FOOD.name,
                note = "Dinner",
                occurredAt = 1_000L,
                walletId = walletId,
                createdAt = 1_000L,
                isAutoCapture = true,
            ),
        )

    private suspend fun seedSplit(
        id: Long,
        transactionId: Long,
        amountCents: Long,
        isPaid: Boolean,
        paidAt: Long? = null,
    ) {
        database.billSplitDao().upsert(
            BillSplitEntity(
                scopeKey = "LOCAL",
                id = id,
                transactionId = transactionId,
                debtorName = "Ban A",
                amountCents = amountCents,
                isPaid = isPaid,
                memoCode = "NP$transactionId BAN A",
                paidAt = paidAt,
                createdAt = 1_000L,
            ),
        )
    }
}
