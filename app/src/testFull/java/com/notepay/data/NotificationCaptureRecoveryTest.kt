package com.notepay.data

import androidx.room.Room
import androidx.room.withTransaction
import com.google.common.truth.Truth.assertThat
import com.notepay.data.datastore.NotificationCaptureStore
import com.notepay.data.datastore.PendingBankNotification
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.LedgerAuthority
import com.notepay.data.local.ScopedTransactionAccess
import com.notepay.data.local.ScopedWalletAccess
import com.notepay.data.sync.OwnedOutboxQueue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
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
    private lateinit var authority: LedgerAuthority

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, NotePayDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(NotePayDatabase.LEDGER_CONTROL_CREATE_CALLBACK)
            .build()
        authority=LedgerAuthority(database,Dispatchers.IO)
        runBlocking { authority.open(authority.beginBoundary()) }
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
        addTransaction = AddTransactionUseCase(transactionRepository, walletRepository, Dispatchers.IO)
        receiver = NotificationActionReceiver().also {
            it.addTransaction = addTransaction
            it.ledgerAuthority = authority
            it.suggestCategoryUseCase = mockk<com.notepay.domain.usecase.SuggestCategoryUseCase> {
                io.mockk.every { suggest(any(), any()) } returns Category.OTHER
            }
            it.databaseReadiness = com.notepay.data.local.DatabaseReadiness(database, Dispatchers.IO, authority)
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
        val owner = UUID.randomUUID()
        val actor = LedgerAuthority.VerifiedActor(owner, "synthetic-bearer")
        authority.open(authority.beginBoundary(), actor)
        seedWallet(
            id = 2L,
            isShared = true,
            remoteId = "remote-shared-2",
            sharedRole = SharedWalletRole.OWNER.name,
            scopeKey = actor.scopeKey,
        )
        val syncSaves = AtomicInteger()
        val syncPort = object : SharedTransactionSyncPort {
            override fun prepareTransactionForUpsert(
                wallet: Wallet,
                incoming: Transaction,
                existing: Transaction?,
                nowEpochMs: Long,
            ): Transaction = incoming.copy(
                syncStatus = com.notepay.domain.model.SyncStatus.PENDING,
                createdByUserId = owner.toString(),
                updatedAtEpochMs = 1_000L,
            )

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
        val outbox = database.syncOutboxDao().getAll().single()
        assertThat(outbox.scopeKey).isEqualTo(actor.scopeKey)
        assertThat(outbox.entityId).isEqualTo(firstId.toString())
        assertThat(outbox.operationId).isEqualTo(operationId)
    }

    @Test
    fun oldPendingAfterLedgerReplacementCannotUseRecreatedNumericWalletOrLearn() = runTest {
        seedWallet()
        val old = pending().copy(fingerprint = UUID.randomUUID().toString())
        captureStore.savePending(old)
        val former = checkNotNull(authority.permit.value)
        // Actual Room transaction simulates a completed durable restore with
        // the same wallet ID. No provider or application restore is implied.
        authority.withRestoreExclusive {
            val control = checkNotNull(database.ledgerControlDao().read())
            val next = UUID.randomUUID().toString()
            val restore = UUID.randomUUID().toString()
            database.withTransaction {
                database.openHelper.writableDatabase.execSQL("UPDATE wallets SET name='Synthetic restored wallet' WHERE id=1")
                check(database.ledgerControlDao().markLedgerCommitted(control.epoch, next, restore, "synthetic-marker") == 1)
                check(database.ledgerControlDao().markSettingsApplied(next, restore) == 1)
                check(database.ledgerControlDao().complete(next, restore) == 1)
            }
        }
        // A safe restore must reopen the fresh LOCAL origin; a null permit is not a passing epoch change.
        val restored = checkNotNull(authority.permit.value)
        assertThat(restored.epoch).isNotEqualTo(former.epoch)
        assertThat(restored.accountScope).isNull()
        repeat(2) {
            val decision = captureStore.processPendingDecision(old.id) { receiver.resolvePendingDecision(it, true) }
            assertThat(decision?.approved).isNull()
        }
        assertThat(captureStore.processPendingDecision(old.id) { receiver.resolvePendingDecision(it, false) }?.approved).isNull()
        assertThat(database.transactionDao().getAll()).isEmpty()
        assertThat(captureStore.processPendingDecision(old.id) { null }?.pending).isEqualTo(old)
        assertThat(captureStore.learnedDecision(old.fingerprint)).isEqualTo(com.notepay.data.datastore.LearnedCaptureDecision.NONE)
        val fresh = pending().copy(fingerprint = UUID.randomUUID().toString())
        assertThat(fresh.ledgerEpoch).isEqualTo(restored.epoch)
        assertThat(captureStore.savePending(fresh)).isTrue()
        assertThat(captureStore.processPendingDecision(fresh.id) { receiver.resolvePendingDecision(it, true) }?.approved).isTrue()
        val saved = database.transactionDao().getAll().single()
        assertThat(saved.walletId).isEqualTo(fresh.walletId)
        assertThat(saved.scopeKey).isEqualTo("LOCAL")
        assertThat(saved.amountCents).isEqualTo(fresh.amountCents)
        assertThat(saved.operationId).isEqualTo(fresh.id)
        assertThat(captureStore.processPendingDecision(fresh.id) { null }).isNull()
        assertThat(captureStore.processPendingDecision(old.id) { null }?.pending).isEqualTo(old)
    }

    @Test
    fun legacyPendingWithUnknownOriginCannotWriteOrBeLearned() = runTest {
        seedWallet()
        val old = pending().copy(ledgerEpoch = null, originAccountScope = null, fingerprint = UUID.randomUUID().toString())
        captureStore.savePending(old)
        assertThat(captureStore.processPendingDecision(old.id) { receiver.resolvePendingDecision(it, true) }?.approved).isNull()
        assertThat(captureStore.processPendingDecision(old.id) { receiver.resolvePendingDecision(it, false) }?.approved).isNull()
        assertThat(captureStore.processPendingDecision(old.id) { null }?.pending).isEqualTo(old)
        assertThat(captureStore.learnedDecision(old.fingerprint)).isEqualTo(com.notepay.data.datastore.LearnedCaptureDecision.NONE)
        assertThat(database.transactionDao().getAll()).isEmpty()
    }

    @Test
    fun accountBWithinSameLedgerEpochCannotApproveAccountAQueuedCapture() = runTest {
        seedWallet()
        val actorA = LedgerAuthority.VerifiedActor(UUID.randomUUID(), "synthetic-token-a")
        val a = authority.open(authority.beginBoundary(), actorA)
        val old = pending()
        assertThat(old.originAccountScope).isEqualTo(actorA.scopeKey)
        captureStore.savePending(old)
        val actorB = LedgerAuthority.VerifiedActor(UUID.randomUUID(), "synthetic-token-b")
        val b = authority.open(authority.beginBoundary(), actorB)
        assertThat(b.epoch).isEqualTo(a.epoch)
        assertThat(captureStore.processPendingDecision(old.id) { receiver.resolvePendingDecision(it, true) }?.approved).isNull()
        assertThat(captureStore.processPendingDecision(old.id) { null }?.pending).isEqualTo(old)
        assertThat(database.transactionDao().getAll()).isEmpty()
    }

    private suspend fun seedWallet(
        id: Long = 1L,
        isShared: Boolean = false,
        remoteId: String? = null,
        sharedRole: String? = null,
        scopeKey: String = "LOCAL",
    ) {
        database.walletDao().upsert(
            WalletEntity(scopeKey = scopeKey,
                id = id,
                name = "Wallet",
                initialBalanceCents = 0L,
                iconKey = "cash",
                colorKey = "primary",
                createdAt = 1_000L,
                isShared = isShared,
                remoteId = remoteId,
                sharedRole = sharedRole,
                syncStatus = if (isShared) "SYNCED" else "LOCAL_ONLY",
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
        ledgerEpoch = checkNotNull(authority.permit.value).epoch,
        originAccountScope = authority.permit.value?.accountScope,
    )
}
