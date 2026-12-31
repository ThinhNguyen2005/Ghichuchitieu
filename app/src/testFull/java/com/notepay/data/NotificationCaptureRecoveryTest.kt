package com.notepay.data

import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.notepay.data.datastore.NotificationCaptureStore
import com.notepay.data.datastore.PendingBankNotification
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.entity.WalletEntity
import com.notepay.data.mapper.TransactionMapper
import com.notepay.data.mapper.WalletMapper
import com.notepay.data.repository.CategoryRepositoryImpl
import com.notepay.data.repository.TransactionRepositoryImpl
import com.notepay.data.repository.WalletRepositoryImpl
import com.notepay.service.NotificationActionReceiver
import com.notepay.domain.model.Category
import com.notepay.domain.model.SharedWalletRole
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.model.Wallet
import com.notepay.domain.money.Money
import com.notepay.domain.shared.SharedTransactionSyncPort
import com.notepay.domain.usecase.AddTransactionUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import io.mockk.mockk
import io.mockk.coEvery
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertFailsWith
import kotlin.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class NotificationCaptureRecoveryTest {
    private lateinit var database: NotePayDatabase
    private lateinit var addTransaction: AddTransactionUseCase
    private lateinit var captureStore: NotificationCaptureStore
    private lateinit var transactionRepository: TransactionRepositoryImpl
    private lateinit var walletRepository: WalletRepositoryImpl
    private lateinit var receiver: NotificationActionReceiver

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, NotePayDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        transactionRepository = TransactionRepositoryImpl(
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
        addTransaction = AddTransactionUseCase(transactionRepository, walletRepository, Dispatchers.IO)
        receiver = NotificationActionReceiver().also {
            it.addTransaction = addTransaction
            it.databaseReadiness = com.notepay.data.local.DatabaseReadiness(database, Dispatchers.IO)
        }
        captureStore = NotificationCaptureStore(context)
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun blockedStorageKeepsPendingDecisionForRetryWithoutWriting() = runTest {
        seedWallet()
        val pending = pending()
        captureStore.savePending(pending)
        receiver.databaseReadiness = mockk<com.notepay.data.local.DatabaseReadiness> {
            coEvery { ensureReady(any()) } returns false
        }
        val decision = captureStore.processPendingDecision(pending.id) {
            receiver.resolvePendingDecision(it, approved = true)
        }
        assertThat(decision?.approved).isNull()
        assertThat(database.transactionDao().getAll()).isEmpty()
        assertThat(captureStore.processPendingDecision(pending.id) { null }?.pending?.id).isEqualTo(pending.id)
    }

    @Test
    fun cancellationBeforeWrite_keepsPendingForRetry() = runTest {
        val pending = pending()
        captureStore.savePending(pending)

        assertFailsWith<CancellationException> {
            captureStore.processPendingDecision(pending.id) {
                throw CancellationException("cancel before write")
            }
        }

        val retry = captureStore.processPendingDecision(pending.id) { null }
        assertThat(retry?.pending?.id).isEqualTo(pending.id)
        assertThat(retry?.approved).isNull()
        assertThat(addTransaction.isAutoCaptureSaved(pending.id)).isFalse()
    }

    @Test
    fun committedApprovalRetry_reusesExistingTransaction() = runTest {
        seedWallet()
        val operationId = UUID.randomUUID().toString()
        val transaction = transaction(operationId)

        val writes = listOf(
            async(Dispatchers.IO) { addTransaction.addPendingAutoCapture(transaction).getOrThrow() },
            async(Dispatchers.IO) { addTransaction.addPendingAutoCapture(transaction).getOrThrow() },
        ).map { it.await() }

        assertThat(writes.distinct()).hasSize(1)
        assertThat(database.transactionDao().getAll()).hasSize(1)
        assertThat(addTransaction.isAutoCaptureSaved(operationId)).isTrue()
    }

    @Test
    fun ordinaryUndoUpsert_doesNotDeduplicateAgainstAutoCaptureTombstone() = runTest {
        seedWallet()
        val operationId = UUID.randomUUID().toString()
        val originalId = transactionRepository.upsert(transaction(operationId))
        database.transactionDao().markSoftDeleted(
            id = originalId,
            deletedAtEpochMs = 2_000L,
            updatedAtEpochMs = 2_000L,
            syncStatus = "LOCAL_ONLY",
        )

        val restoredId = addTransaction(transaction(operationId).copy(id = 0L)).getOrThrow()

        assertThat(restoredId).isNotEqualTo(originalId)
        assertThat(database.transactionDao().getById(originalId)?.deletedAtEpochMs).isEqualTo(2_000L)
        assertThat(database.transactionDao().observeAll().first()).hasSize(1)
    }

    @Test
    fun cancellationAfterCommit_lateDeclineFinalizesApprovalOnce() = runTest {
        seedWallet()
        val pending = pending()
        val fingerprint = "recovery-${UUID.randomUUID()}"
        val priorApproval = pending().copy(fingerprint = fingerprint)
        captureStore.savePending(priorApproval)
        captureStore.processPendingDecision(priorApproval.id) { true }
        assertThat(captureStore.learnedDecision(fingerprint).name).isEqualTo("NONE")
        val interruptedApproval = pending.copy(fingerprint = fingerprint)
        captureStore.savePending(interruptedApproval)

        assertFailsWith<CancellationException> {
            captureStore.processPendingDecision(interruptedApproval.id) { pendingDecision ->
                addTransaction.addPendingAutoCapture(transaction(pendingDecision.id)).getOrThrow()
                assertThat(addTransaction.isAutoCaptureSaved(pendingDecision.id)).isTrue()
                throw CancellationException("cancel after commit")
            }
        }
        assertThat(database.transactionDao().getAll()).hasSize(1)

        val decision = captureStore.processPendingDecision(interruptedApproval.id) { pendingDecision ->
            receiver.resolvePendingDecision(pendingDecision, approved = false)
        }
        assertThat(decision?.approved).isTrue()
        assertThat(captureStore.learnedDecision(fingerprint).name).isEqualTo("APPROVED")
        assertThat(captureStore.processPendingDecision(interruptedApproval.id) { true }).isNull()
        assertThat(database.transactionDao().getAll()).hasSize(1)
    }

    @Test
    fun concurrentSameIdDecision_onlyFirstDecisionRuns() = runTest {
        val pending = pending()
        captureStore.savePending(pending)
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondProcessCalls = AtomicInteger()

        val first = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            captureStore.processPendingDecision(pending.id) {
                firstEntered.complete(Unit)
                releaseFirst.await()
                true
            }
        }
        firstEntered.await()
        val second = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            captureStore.processPendingDecision(pending.id) {
                secondProcessCalls.incrementAndGet()
                false
            }
        }
        releaseFirst.complete(Unit)

        assertThat(first.await()?.approved).isTrue()
        assertThat(second.await()).isNull()
        assertThat(secondProcessCalls.get()).isEqualTo(0)
    }

    @Test
    fun retrySharedWalletPendingAutoCapture_skipsDuplicateSyncEnqueue() = runTest {
        seedWallet(
            id = 2L,
            isShared = true,
            remoteId = "remote-shared-2",
            sharedRole = SharedWalletRole.OWNER.name,
        )
        val syncSaves = AtomicInteger()
        val syncPort = object : SharedTransactionSyncPort {
            override fun prepareTransactionForUpsert(
                wallet: Wallet,
                incoming: Transaction,
                existing: Transaction?,
                nowEpochMs: Long,
            ): Transaction = incoming

            override suspend fun saveSharedTransaction(wallet: Wallet, write: suspend () -> Long): Long {
                syncSaves.incrementAndGet()
                return write()
            }

            override suspend fun saveSharedTransferPair(
                fromWallet: Wallet,
                toWallet: Wallet,
                writePair: suspend () -> Pair<Long, Long>,
            ): Pair<Long, Long> {
                syncSaves.incrementAndGet()
                return writePair()
            }

            override suspend fun enqueueSharedTransactionInTransaction(wallet: Wallet, transactionId: Long) {
                syncSaves.incrementAndGet()
            }

            override fun scheduleSync() = Unit

            override suspend fun retryTransactionSync(wallet: Wallet, transactionId: Long): Boolean = false

            override suspend fun deleteSharedTransaction(wallet: Wallet, txId: Long, nowEpochMs: Long): Boolean = false

            override suspend fun deleteSharedTransactionInTransaction(
                wallet: Wallet,
                txId: Long,
                nowEpochMs: Long,
            ): Boolean = false
        }
        val sharedAddTransaction = AddTransactionUseCase(
            transactionRepo = transactionRepository,
            walletRepo = walletRepository,
            dispatcher = Dispatchers.IO,
            sharedWalletCoordinator = syncPort,
        )
        val operationId = UUID.randomUUID().toString()
        val tx = transaction(operationId).copy(walletId = 2L)

        val firstId = sharedAddTransaction.addPendingAutoCapture(tx).getOrThrow()
        val secondId = sharedAddTransaction.addPendingAutoCapture(tx).getOrThrow()

        assertThat(secondId).isEqualTo(firstId)
        assertThat(syncSaves.get()).isEqualTo(1)
        assertThat(database.transactionDao().getAll()).hasSize(1)
    }

    private suspend fun seedWallet(
        id: Long = 1L,
        isShared: Boolean = false,
        remoteId: String? = null,
        sharedRole: String? = null,
    ) {
        database.walletDao().upsert(
            WalletEntity(
                id = id,
                name = "Wallet",
                initialBalanceCents = 0L,
                iconKey = "cash",
                colorKey = "primary",
                createdAt = 1_000L,
                isShared = isShared,
                remoteId = remoteId,
                sharedRole = sharedRole,
            ),
        )
    }

    private fun transaction(operationId: String) = Transaction(
        amount = Money(12_500L),
        type = TransactionType.EXPENSE,
        category = Category.OTHER,
        note = "Coffee",
        occurredAt = Instant.fromEpochMilliseconds(1_000L),
        walletId = 1L,
        isAutoCapture = true,
        operationId = operationId,
    )

    private fun pending() = PendingBankNotification(
        id = UUID.randomUUID().toString(),
        fingerprint = "test-fingerprint",
        dedupeKey = UUID.randomUUID().toString(),
        amountCents = 12_500L,
        type = TransactionType.EXPENSE,
        note = "Coffee",
        walletId = 1L,
        primaryPackageName = "test.bank",
        createdAtMillis = 1_000L,
    )
}
