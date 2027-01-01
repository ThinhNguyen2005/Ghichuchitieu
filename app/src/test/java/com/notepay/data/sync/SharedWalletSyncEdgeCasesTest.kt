package com.notepay.data.sync

import android.content.Context
import androidx.core.content.edit
import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.entity.DebtEntity
import com.notepay.data.local.entity.DebtPaymentEntity
import com.notepay.data.local.entity.SyncOutboxEntity
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import com.notepay.data.mapper.TransactionMapper
import com.notepay.data.mapper.WalletMapper
import com.notepay.data.remote.supabase.SharedTransactionRemoteGateway
import com.notepay.data.remote.supabase.SupabaseClientProvider
import com.notepay.data.remote.supabase.dto.OutboxTransactionPayload
import com.notepay.data.remote.supabase.dto.RemoteSharedTransactionDto
import com.notepay.data.repository.SharedPrefsSyncCursorStore
import com.notepay.data.repository.SharedWalletRepositoryImpl
import com.notepay.domain.model.AuthUser
import com.notepay.domain.model.Category
import com.notepay.domain.model.SharedWalletRole
import com.notepay.domain.model.SyncStatus
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.repository.AuthRepository
import com.notepay.domain.repository.SharedWalletCurrencyConflictException
import com.notepay.domain.repository.SharedWalletLedgerConflictException
import com.notepay.domain.shared.SharedWalletPermissionDeniedException
import io.github.jan.supabase.SupabaseClient
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import kotlin.test.assertFailsWith
import kotlin.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class SharedWalletSyncEdgeCasesTest {

    private lateinit var context: Context
    private lateinit var database: NotePayDatabase
    private lateinit var restartDbFile: File
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }
    private val walletMapper = WalletMapper()
    private val transactionMapper = TransactionMapper()
    private var fixedTimeMs = 1_760_000_000_000L
    private var currentUser: AuthUser? = AuthUser(uid = "uid-alice", displayName = "Alice")

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(SharedPrefsSyncCursorStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit { clear() }
        restartDbFile = context.getDatabasePath("issue-89-sync-restart.db")
        deleteDbFiles(restartDbFile)
        database = Room.inMemoryDatabaseBuilder(context, NotePayDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        database.close()
        deleteDbFiles(restartDbFile)
        context.getSharedPreferences(SharedPrefsSyncCursorStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit { clear() }
    }

    @Test
    fun offline_restart_reconnect_replaysOutboxOnceAndKeepsStatsConsistent() = runTest {
        val db1 = openFileDb(restartDbFile)
        try {
            val walletId = insertSharedWallet(db1, remoteId = "remote-restart-1", role = SharedWalletRole.OWNER)
            val opId = UUID.randomUUID().toString()
            val txId = db1.transactionDao().upsert(
                sampleEntity(
                    walletId = walletId,
                    amountCents = 85_000_00L,
                    note = "Offline dinner",
                    operationId = opId,
                    syncStatus = SyncStatus.PENDING.name,
                    createdByUserId = "uid-alice",
                ),
            )
            val offlineProcessor = newProcessor(db1, ScriptedRemoteGateway(isAvailable = false))
            offlineProcessor.enqueueTransactionUpsert("remote-restart-1", requireNotNull(db1.transactionDao().getById(txId)))

            val offlineResult = offlineProcessor.processPending()
            assertThat(offlineResult.skippedCount).isEqualTo(1)
            assertThat(offlineResult.syncedCount).isEqualTo(0)
            assertThat(db1.syncOutboxDao().getByOperationId(opId)?.status).isEqualTo(SyncOutboxEntity.STATUS_PENDING)
        } finally {
            db1.close()
        }

        // Simulate process restart by opening a fresh Room instance backed by the same SQLite file.
        val db2 = openFileDb(restartDbFile)
        try {
            val onlineGateway = ScriptedRemoteGateway(isAvailable = true)
            val onlineProcessor = newProcessor(db2, onlineGateway)

            val firstReplay = onlineProcessor.processPending()
            val secondReplay = onlineProcessor.processPending()

            assertThat(firstReplay.syncedCount).isEqualTo(1)
            assertThat(firstReplay.failedCount).isEqualTo(0)
            assertThat(secondReplay).isEqualTo(SyncProcessResult())
            assertThat(onlineGateway.upsertedPayloads).hasSize(1)
            assertThat(onlineGateway.upsertedPayloads.single().operationId).isEqualTo(
                db2.transactionDao().getAll().single().operationId,
            )
            assertThat(db2.syncOutboxDao().getAll()).isEmpty()

            val synced = db2.transactionDao().getAll().single()
            assertThat(synced.syncStatus).isEqualTo(SyncStatus.SYNCED.name)
            assertThat(synced.remoteId).isEqualTo("remote-${synced.operationId}")

            val stats = db2.transactionDao().observeWalletStats(fixedTimeMs - 1_000L, fixedTimeMs + 1_000L).first()
            assertThat(stats).hasSize(1)
            assertThat(stats.single().allTimeExpenseCents).isEqualTo(85_000_00L)
            assertThat(stats.single().txCount).isEqualTo(1)
        } finally {
            db2.close()
        }
    }

    @Test
    fun delayedResponse_forOlderEdit_preservesNewerEditAndOutboxUntilSecondPush() = runTest {
        val walletId = insertSharedWallet(database, remoteId = "remote-delay-1", role = SharedWalletRole.OWNER)
        val opId = UUID.randomUUID().toString()
        val txId = database.transactionDao().upsert(
            sampleEntity(
                walletId = walletId,
                amountCents = 100_000_00L,
                note = "Version 1",
                operationId = opId,
                syncStatus = SyncStatus.PENDING.name,
                updatedAtEpochMs = fixedTimeMs,
            ),
        )
        val enteredV1 = CompletableDeferred<Unit>()
        val releaseV1 = CompletableDeferred<Unit>()
        val gateway = ScriptedRemoteGateway(isAvailable = true) { _, callIndex ->
            if (callIndex == 0) {
                enteredV1.complete(Unit)
                releaseV1.await()
            }
        }
        val processor = newProcessor(database, gateway)
        processor.enqueueTransactionUpsert("remote-delay-1", requireNotNull(database.transactionDao().getById(txId)))

        val firstPush = async { processor.processPending() }
        enteredV1.await()

        val v2 = requireNotNull(database.transactionDao().getById(txId)).copy(
            amountCents = 250_000_00L,
            note = "Version 2",
            updatedAtEpochMs = fixedTimeMs + 100L,
            syncStatus = SyncStatus.PENDING.name,
        )
        database.transactionDao().upsert(v2)
        processor.enqueueTransactionUpsert("remote-delay-1", v2)

        releaseV1.complete(Unit)
        firstPush.await()

        val localAfterV1 = requireNotNull(database.transactionDao().getById(txId))
        assertThat(localAfterV1.amountCents).isEqualTo(250_000_00L)
        assertThat(localAfterV1.note).isEqualTo("Version 2")
        assertThat(localAfterV1.syncStatus).isEqualTo(SyncStatus.PENDING.name)
        val queuedV2 = requireNotNull(database.syncOutboxDao().getByOperationId(opId))
        assertThat(queuedV2.status).isEqualTo(SyncOutboxEntity.STATUS_PENDING)
        val payloadV2 = json.decodeFromString(OutboxTransactionPayload.serializer(), queuedV2.payloadJson)
        assertThat(payloadV2.amountMinor).isEqualTo(250_000_00L)
        assertThat(payloadV2.note).isEqualTo("Version 2")
        assertThat(payloadV2.operationId).isEqualTo(opId)

        val midStats = database.transactionDao().observeWalletStats(fixedTimeMs - 1_000L, fixedTimeMs + 1_000L).first()
        assertThat(midStats.single().allTimeExpenseCents).isEqualTo(250_000_00L)

        val secondPush = processor.processPending()
        assertThat(secondPush.syncedCount).isEqualTo(1)
        assertThat(gateway.upsertedPayloads.map { it.amountMinor }).containsExactly(100_000_00L, 250_000_00L).inOrder()
        assertThat(gateway.upsertedPayloads.map { it.note }).containsExactly("Version 1", "Version 2").inOrder()
        assertThat(gateway.upsertedPayloads.map { it.operationId }.toSet()).containsExactly(opId)
        assertThat(database.transactionDao().getById(txId)?.syncStatus).isEqualTo(SyncStatus.SYNCED.name)
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
    }

    @Test
    fun revokedSharedWalletPermission_blocksAutomaticReplayAndExplicitRetryKeepsLedgerIdentity() = runTest {
        val walletId = insertSharedWallet(database, remoteId = "remote-revoked-1", role = SharedWalletRole.EDITOR)
        val wallet = walletMapper.toDomain(requireNotNull(database.walletDao().getById(walletId)))
        val opId = UUID.randomUUID().toString()
        val txId = database.transactionDao().upsert(
            sampleEntity(
                walletId = walletId,
                amountCents = 60_000_00L,
                note = "Pending before revoke",
                operationId = opId,
                syncStatus = SyncStatus.PENDING.name,
                createdByUserId = "uid-alice",
            ),
        )
        var permissionGranted = false
        val attemptedPayloads = mutableListOf<RemoteSharedTransactionDto>()
        val gateway = ScriptedRemoteGateway(isAvailable = true) { payload, _ ->
            attemptedPayloads += payload
            if (!permissionGranted) {
                throw SharedWalletPermissionDeniedException("RLS 42501: membership revoked")
            }
        }
        val processor = newProcessor(database, gateway)
        val coordinator = newCoordinator(processor)
        val before = requireNotNull(database.transactionDao().getById(txId))
        processor.enqueueTransactionUpsert("remote-revoked-1", before)
        val queued = requireNotNull(database.syncOutboxDao().getByOperationId(opId))

        fixedTimeMs += 1_000L
        val denied = processor.processPending()
        assertThat(denied.failedCount).isEqualTo(1)
        assertThat(denied.syncedCount).isEqualTo(0)

        val blocked = requireNotNull(database.syncOutboxDao().getByOperationId(opId))
        assertThat(blocked.status).isEqualTo(SyncOutboxEntity.STATUS_FAILED)
        assertThat(blocked.retryCount).isEqualTo(1)
        assertThat(blocked.lastError).isEqualTo(SyncOutboxEntity.ERROR_PERMISSION_DENIED)
        assertThat(blocked.payloadJson).isEqualTo(queued.payloadJson)
        assertThat(database.syncOutboxDao().observePendingCount().first()).isEqualTo(1)
        assertThat(database.syncOutboxDao().getBacklog(SyncOutboxProcessor.DEFAULT_MAX_RETRIES).retryableCount)
            .isEqualTo(0)
        val local = requireNotNull(database.transactionDao().getById(txId))
        assertThat(local).isEqualTo(before.copy(syncStatus = SyncStatus.FAILED.name))
        assertThat(gateway.upsertedPayloads).isEmpty()

        // Even if the network is healthy again, neither background passes nor a
        // subsequent membership grant may revive this operation automatically.
        repeat(SyncOutboxProcessor.DEFAULT_MAX_RETRIES) {
            fixedTimeMs += 1_000L
            assertThat(processor.processPending()).isEqualTo(SyncProcessResult())
        }
        permissionGranted = true
        assertThat(processor.processPending()).isEqualTo(SyncProcessResult())
        assertThat(gateway.attemptCount).isEqualTo(1)

        // The user retries the existing transaction explicitly after permission
        // recovery; do not create a second transaction or a new idempotency key.
        assertThat(coordinator.retryTransactionSync(wallet, txId)).isTrue()
        val retried = requireNotNull(database.syncOutboxDao().getByOperationId(opId))
        assertThat(retried.status).isEqualTo(SyncOutboxEntity.STATUS_PENDING)
        assertThat(retried.lastError).isNull()
        assertThat(retried.retryCount).isEqualTo(0)
        assertThat(retried.payloadJson).isEqualTo(queued.payloadJson)
        assertThat(database.transactionDao().getById(txId)).isEqualTo(before)

        val synced = processor.processPending()
        assertThat(synced.syncedCount).isEqualTo(1)
        assertThat(synced.failedCount).isEqualTo(0)
        assertThat(processor.processPending()).isEqualTo(SyncProcessResult())
        assertThat(gateway.attemptCount).isEqualTo(2)
        assertThat(attemptedPayloads).hasSize(2)
        assertThat(attemptedPayloads[1]).isEqualTo(attemptedPayloads[0])
        assertThat(gateway.upsertedPayloads).hasSize(1)
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
        val syncedTx = database.transactionDao().getAll().single()
        assertThat(syncedTx.id).isEqualTo(txId)
        assertThat(syncedTx.operationId).isEqualTo(opId)
        assertThat(syncedTx.syncStatus).isEqualTo(SyncStatus.SYNCED.name)
        assertThat(syncedTx.amountCents).isEqualTo(before.amountCents)
        assertThat(syncedTx.note).isEqualTo(before.note)
        val stats = database.transactionDao().observeWalletStats(before.occurredAt - 1_000L, before.occurredAt + 1_000L)
            .first().single()
        assertThat(stats.allTimeExpenseCents).isEqualTo(60_000_00L)
        assertThat(stats.txCount).isEqualTo(1)
    }

    @Test
    fun ordinarySharedDeleteCannotRemoveLinkedRepaymentOrQueueTombstone() = runTest {
        val walletId = insertSharedWallet(database, "remote-debt-pay", SharedWalletRole.OWNER)
        val wallet = walletMapper.toDomain(requireNotNull(database.walletDao().getById(walletId)))
        val transaction = sampleEntity(walletId, 600L, "Synthetic payment", "op-shared-pay", SyncStatus.SYNCED.name)
            .copy(type = TransactionType.INCOME.name)
        val transactionId = database.transactionDao().upsert(transaction)
        val debtId = database.debtDao().insertDebt(
            DebtEntity(personName = "Synthetic", type = "LEND", originalAmountCents = 1_000L, walletId = walletId, createdAt = fixedTimeMs),
        )
        val payment = DebtPaymentEntity(debtId = debtId, amountCents = 600L, walletId = walletId,
            paidAt = fixedTimeMs, transactionId = transactionId)
        val paymentId = database.debtDao().insertPayment(payment)
        val processor = newProcessor(database, ScriptedRemoteGateway(isAvailable = false))
        val coordinator = newCoordinator(processor)

        assertFailsWith<SharedWalletLedgerConflictException> {
            coordinator.deleteSharedTransaction(wallet, transactionId, fixedTimeMs + 1)
        }
        assertThat(database.transactionDao().getById(transactionId)).isEqualTo(transaction.copy(id = transactionId))
        assertThat(database.debtDao().getPaymentById(paymentId)).isEqualTo(payment.copy(id = paymentId))
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
    }

    @Test
    fun retryRechecksStoredWalletIdentityCurrencyAndActorBeforeRequeuing() = runTest {
        val walletId = insertSharedWallet(database, remoteId = "remote-retry", role = SharedWalletRole.OWNER)
        val originalWallet = requireNotNull(database.walletDao().getById(walletId))
        val screenWallet = walletMapper.toDomain(originalWallet)
        val queuedTransaction = sampleEntity(
            walletId = walletId,
            amountCents = 7_500L,
            note = "Synthetic repayment",
            operationId = "retry-operation",
            syncStatus = SyncStatus.PENDING.name,
            createdByUserId = "uid-alice",
        )
        val transactionId = database.transactionDao().upsert(queuedTransaction)
        val gateway = ScriptedRemoteGateway(isAvailable = true) { _, _ ->
            throw SharedWalletPermissionDeniedException()
        }
        val processor = newProcessor(database, gateway)
        processor.enqueueTransactionUpsert("remote-retry", queuedTransaction.copy(id = transactionId))
        assertThat(processor.processPending().failedCount).isEqualTo(1)
        val before = requireNotNull(database.transactionDao().getById(transactionId))
        val failed = database.syncOutboxDao().getAll().single()
        assertThat(failed.retryCount).isEqualTo(1)
        val coordinator = newCoordinator(processor)

        val editorWallet = originalWallet.copy(sharedRole = SharedWalletRole.EDITOR.name)
        database.walletDao().upsert(originalWallet.copy(sharedRole = SharedWalletRole.VIEWER.name))
        assertThat(coordinator.retryTransactionSync(screenWallet, transactionId)).isFalse()

        database.walletDao().upsert(editorWallet)
        currentUser = AuthUser(uid = "uid-bob", displayName = "Bob")
        assertThat(coordinator.retryTransactionSync(screenWallet, transactionId)).isFalse()

        currentUser = AuthUser(uid = "uid-alice", displayName = "Alice")
        for (changedWallet in listOf(
            editorWallet.copy(isShared = false),
            editorWallet.copy(remoteId = "remote-replacement"),
            editorWallet.copy(currencyCode = "USD"),
            editorWallet.copy(syncStatus = SyncStatus.FAILED.name),
        )) {
            database.walletDao().upsert(editorWallet)
            database.walletDao().upsert(changedWallet)
            assertThat(coordinator.retryTransactionSync(screenWallet, transactionId)).isFalse()
        }
        assertThat(database.transactionDao().getById(transactionId)).isEqualTo(before)
        assertThat(database.syncOutboxDao().getAll()).containsExactly(failed)

        database.walletDao().upsert(editorWallet)
        val wrongBinding = failed.copy(walletRemoteId = "remote-other")
        database.syncOutboxDao().upsert(wrongBinding)
        assertThat(coordinator.retryTransactionSync(screenWallet, transactionId)).isFalse()
        assertThat(database.transactionDao().getById(transactionId)).isEqualTo(before)
        assertThat(database.syncOutboxDao().getAll()).containsExactly(wrongBinding)

        database.syncOutboxDao().upsert(failed)
        assertThat(coordinator.retryTransactionSync(screenWallet, transactionId)).isTrue()
        val pending = database.syncOutboxDao().getAll().single()
        assertThat(pending.operationId).isEqualTo(failed.operationId)
        assertThat(pending.payloadJson).isEqualTo(failed.payloadJson)
        assertThat(pending.retryCount).isEqualTo(0)
        assertThat(pending.status).isEqualTo(SyncOutboxEntity.STATUS_PENDING)
        assertThat(database.transactionDao().getById(transactionId))
            .isEqualTo(before.copy(syncStatus = SyncStatus.PENDING.name))
    }

    @Test
    fun commitRechecksWalletBindingCurrencyAndRoleAfterPreparation() = runTest {
        val walletId = insertSharedWallet(database, "remote-commit", SharedWalletRole.OWNER)
        val walletRow = requireNotNull(database.walletDao().getById(walletId))
        val wallet = walletMapper.toDomain(walletRow)
        val processor = newProcessor(database, ScriptedRemoteGateway(isAvailable = false))
        val coordinator = newCoordinator(processor)
        val draft = sampleEntity(
            walletId, 1_500L, "Synthetic draft", operationId = null, syncStatus = SyncStatus.LOCAL_ONLY.name,
        )
        val prepared = coordinator.prepareTransactionForUpsert(
            wallet, transactionMapper.toDomain(draft), existing = null, nowEpochMs = fixedTimeMs,
        )
        val persist = suspend { database.transactionDao().upsert(transactionMapper.toEntity(prepared)) }

        database.walletDao().upsert(walletRow.copy(sharedRole = SharedWalletRole.VIEWER.name))
        assertFailsWith<SharedWalletPermissionDeniedException> { coordinator.saveSharedTransaction(wallet, persist) }
        database.walletDao().upsert(walletRow.copy(remoteId = "remote-replacement"))
        assertFailsWith<SharedWalletPermissionDeniedException> { coordinator.saveSharedTransaction(wallet, persist) }
        database.walletDao().upsert(walletRow.copy(currencyCode = "USD"))
        assertFailsWith<SharedWalletCurrencyConflictException> { coordinator.saveSharedTransaction(wallet, persist) }
        assertThat(database.transactionDao().getAll()).isEmpty()
        assertThat(database.syncOutboxDao().getAll()).isEmpty()

        database.walletDao().upsert(walletRow)
        val transactionId = coordinator.saveSharedTransaction(wallet, persist)
        assertThat(database.transactionDao().getById(transactionId)?.operationId).isEqualTo(prepared.operationId)
        assertThat(database.syncOutboxDao().getAll().single().walletRemoteId).isEqualTo("remote-commit")
    }

    @Test
    fun retryTransactionSync_persistsGeneratedOperationIdForLegacyFailedRow() = runTest {
        val walletId = insertSharedWallet(database, remoteId = "remote-legacy-retry", role = SharedWalletRole.OWNER)
        val wallet = walletMapper.toDomain(requireNotNull(database.walletDao().getById(walletId)))
        val txId = database.transactionDao().upsert(
            sampleEntity(
                walletId = walletId,
                amountCents = 40_000_00L,
                note = "Legacy failed tx",
                operationId = null,
                syncStatus = SyncStatus.FAILED.name,
                updatedAtEpochMs = fixedTimeMs,
            ),
        )
        val gateway = ScriptedRemoteGateway(isAvailable = true)
        val processor = newProcessor(database, gateway)
        val coordinator = newCoordinator(processor)

        val scheduled = coordinator.retryTransactionSync(wallet, txId)

        assertThat(scheduled).isTrue()
        val pendingTx = requireNotNull(database.transactionDao().getById(txId))
        val outboxRow = database.syncOutboxDao().getAll().single()
        assertThat(pendingTx.operationId).isNotNull()
        assertThat(pendingTx.operationId).isNotEmpty()
        assertThat(outboxRow.operationId).isEqualTo(pendingTx.operationId)
        assertThat(pendingTx.syncStatus).isEqualTo(SyncStatus.PENDING.name)

        val result = processor.processPending()
        assertThat(result.syncedCount).isEqualTo(1)
        val syncedTx = requireNotNull(database.transactionDao().getById(txId))
        assertThat(syncedTx.syncStatus).isEqualTo(SyncStatus.SYNCED.name)
        assertThat(syncedTx.remoteId).isEqualTo("remote-${pendingTx.operationId}")
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
    }

    @Test
    fun retryTransactionSync_alignsZeroUpdatedAtAndOperationIdForLegacyFailedRow() = runTest {
        val walletId = insertSharedWallet(database, remoteId = "remote-legacy-zero-ts", role = SharedWalletRole.OWNER)
        val wallet = walletMapper.toDomain(requireNotNull(database.walletDao().getById(walletId)))
        val txId = database.transactionDao().upsert(
            sampleEntity(
                walletId = walletId,
                amountCents = 55_000_00L,
                note = "Legacy failed tx zero timestamp",
                operationId = null,
                syncStatus = SyncStatus.FAILED.name,
                updatedAtEpochMs = 0L,
            ),
        )
        val gateway = ScriptedRemoteGateway(isAvailable = true)
        val processor = newProcessor(database, gateway)
        val coordinator = newCoordinator(processor)

        val scheduled = coordinator.retryTransactionSync(wallet, txId)

        assertThat(scheduled).isTrue()
        val pendingTx = requireNotNull(database.transactionDao().getById(txId))
        val outboxRow = database.syncOutboxDao().getAll().single()
        val payload = json.decodeFromString(OutboxTransactionPayload.serializer(), outboxRow.payloadJson)
        assertThat(pendingTx.operationId).isEqualTo(outboxRow.operationId)
        assertThat(pendingTx.updatedAtEpochMs).isEqualTo(fixedTimeMs)
        assertThat(payload.updatedAtEpochMs).isEqualTo(fixedTimeMs)
        assertThat(pendingTx.syncStatus).isEqualTo(SyncStatus.PENDING.name)

        val result = processor.processPending()
        assertThat(result.syncedCount).isEqualTo(1)
        val syncedTx = requireNotNull(database.transactionDao().getById(txId))
        assertThat(syncedTx.syncStatus).isEqualTo(SyncStatus.SYNCED.name)
        assertThat(syncedTx.remoteId).isEqualTo("remote-${pendingTx.operationId}")
        assertThat(syncedTx.updatedAtEpochMs).isEqualTo(fixedTimeMs)
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
    }

    @Test
    fun enqueueTransactionUpsert_alignsZeroUpdatedAtAndBlankOperationIdOnExistingRow() = runTest {
        val walletId = insertSharedWallet(database, remoteId = "remote-enqueue-zero-ts", role = SharedWalletRole.OWNER)
        val txId = database.transactionDao().upsert(
            sampleEntity(
                walletId = walletId,
                amountCents = 33_000_00L,
                note = "Legacy pending tx zero timestamp",
                operationId = "",
                syncStatus = SyncStatus.PENDING.name,
                updatedAtEpochMs = 0L,
            ),
        )
        val legacyRow = requireNotNull(database.transactionDao().getById(txId))
        val gateway = ScriptedRemoteGateway(isAvailable = true)
        val processor = newProcessor(database, gateway)

        val opId = processor.enqueueTransactionUpsert("remote-enqueue-zero-ts", legacyRow)
        val alignedLocal = requireNotNull(database.transactionDao().getById(txId))
        val outboxRow = requireNotNull(database.syncOutboxDao().getByOperationId(opId))
        val payload = json.decodeFromString(OutboxTransactionPayload.serializer(), outboxRow.payloadJson)
        assertThat(alignedLocal.operationId).isEqualTo(opId)
        assertThat(alignedLocal.updatedAtEpochMs).isEqualTo(fixedTimeMs)
        assertThat(payload.updatedAtEpochMs).isEqualTo(fixedTimeMs)

        val result = processor.processPending()
        assertThat(result.syncedCount).isEqualTo(1)
        val synced = requireNotNull(database.transactionDao().getById(txId))
        assertThat(synced.syncStatus).isEqualTo(SyncStatus.SYNCED.name)
        assertThat(synced.remoteId).isEqualTo("remote-$opId")
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
    }

    @Test
    fun conflictResolution_missingOrInvalidRemoteTimestamp_keepsTimestampedLocalRow() = runTest {
        val walletId = insertSharedWallet(database, remoteId = "remote-lww-ts", role = SharedWalletRole.OWNER)
        val opId = UUID.randomUUID().toString()
        val txId = database.transactionDao().upsert(
            sampleEntity(
                walletId = walletId,
                amountCents = 90_000_00L,
                note = "Local valid edit",
                remoteId = "remote-tx-ts",
                operationId = opId,
                syncStatus = SyncStatus.SYNCED.name,
                updatedAtEpochMs = fixedTimeMs,
            ),
        )
        val processor = newProcessor(database, ScriptedRemoteGateway(isAvailable = true))

        val missingTimestamp = remoteDto(
            id = "remote-tx-ts",
            operationId = opId,
            walletRemoteId = "remote-lww-ts",
            note = "Remote null timestamp",
            updatedAt = null,
        )
        val invalidTimestamp = missingTimestamp.copy(updatedAt = "not-an-iso-timestamp", note = "Remote bad timestamp")

        assertThat(processor.applyRemoteTransaction(missingTimestamp, walletId))
            .isEqualTo(ConflictResolutionOutcome.KEPT_LOCAL_NEWER)
        assertThat(processor.applyRemoteTransaction(invalidTimestamp, walletId))
            .isEqualTo(ConflictResolutionOutcome.KEPT_LOCAL_NEWER)

        val stored = requireNotNull(database.transactionDao().getById(txId))
        assertThat(stored.note).isEqualTo("Local valid edit")
        assertThat(stored.updatedAtEpochMs).isEqualTo(fixedTimeMs)
    }

    @Test
    fun conflictResolution_tieTimestampAndTombstonePrecedenceRules() = runTest {
        val walletId = insertSharedWallet(database, remoteId = "remote-rules", role = SharedWalletRole.OWNER)
        val processor = newProcessor(database, ScriptedRemoteGateway(isAvailable = true))
        val tsIso = Instant.fromEpochMilliseconds(fixedTimeMs).toString()
        val olderIso = Instant.fromEpochMilliseconds(fixedTimeMs - 5_000L).toString()

        // 1. Tie timestamp on SYNCED row -> remote wins.
        val syncedTxId = database.transactionDao().upsert(
            sampleEntity(
                walletId = walletId,
                amountCents = 50_000_00L,
                note = "Local synced",
                remoteId = "remote-tie-synced",
                operationId = "op-tie-synced",
                syncStatus = SyncStatus.SYNCED.name,
                updatedAtEpochMs = fixedTimeMs,
            ),
        )
        val tieRemote = remoteDto("remote-tie-synced", "op-tie-synced", "remote-rules", "Remote tie wins", tsIso)
        assertThat(processor.applyRemoteTransaction(tieRemote, walletId))
            .isEqualTo(ConflictResolutionOutcome.UPDATED_FROM_REMOTE)
        assertThat(database.transactionDao().getById(syncedTxId)?.note).isEqualTo("Remote tie wins")

        // 2. Local edit newer than remote tombstone -> keep local active row.
        val staleTombstone = tieRemote.copy(updatedAt = olderIso, deletedAt = olderIso, note = "Old delete")
        assertThat(processor.applyRemoteTransaction(staleTombstone, walletId))
            .isEqualTo(ConflictResolutionOutcome.KEPT_LOCAL_NEWER)
        assertThat(database.transactionDao().getById(syncedTxId)?.deletedAtEpochMs).isNull()

        // 3. Local PENDING soft-delete tombstone newer than remote edit -> never resurrect.
        val deletedTxId = database.transactionDao().upsert(
            sampleEntity(
                walletId = walletId,
                amountCents = 30_000_00L,
                note = "Locally deleted",
                remoteId = "remote-local-del",
                operationId = "op-local-del",
                syncStatus = SyncStatus.PENDING.name,
                updatedAtEpochMs = fixedTimeMs,
                deletedAtEpochMs = fixedTimeMs,
            ),
        )
        val staleEdit = remoteDto("remote-local-del", "op-local-del", "remote-rules", "Stale remote edit", olderIso)
        assertThat(processor.applyRemoteTransaction(staleEdit, walletId))
            .isEqualTo(ConflictResolutionOutcome.KEPT_LOCAL_NEWER)
        assertThat(database.transactionDao().getById(deletedTxId)?.deletedAtEpochMs).isEqualTo(fixedTimeMs)
    }

    @Test
    fun accountSwitching_enforcesPermissionsDemotesRemovedWalletAndIsolatesIncomingRows() = runTest {
        val walletAId = insertSharedWallet(database, remoteId = "remote-w-a", role = SharedWalletRole.EDITOR)
        val walletBId = insertSharedWallet(database, remoteId = "remote-w-b", role = SharedWalletRole.OWNER)
        val aliceTxId = database.transactionDao().upsert(
            sampleEntity(
                walletId = walletAId,
                amountCents = 70_000_00L,
                note = "Alice pending tx",
                operationId = "op-alice-1",
                syncStatus = SyncStatus.PENDING.name,
                createdByUserId = "uid-alice",
            ),
        )
        val gateway = ScriptedRemoteGateway(isAvailable = true)
        val processor = newProcessor(database, gateway)
        processor.enqueueTransactionUpsert("remote-w-a", requireNotNull(database.transactionDao().getById(aliceTxId)))
        val coordinator = newCoordinator(processor)

        // Switch active account to Bob.
        currentUser = AuthUser(uid = "uid-bob", displayName = "Bob")
        val walletA = walletMapper.toDomain(requireNotNull(database.walletDao().getById(walletAId)))
        val aliceTx = transactionMapper.toDomain(requireNotNull(database.transactionDao().getById(aliceTxId)))

        assertFailsWith<SharedWalletPermissionDeniedException> {
            coordinator.prepareTransactionForUpsert(walletA, aliceTx.copy(note = "Bob edit"), aliceTx, fixedTimeMs + 10L)
        }
        assertFailsWith<SharedWalletPermissionDeniedException> {
            coordinator.deleteSharedTransaction(walletA, aliceTxId, fixedTimeMs + 10L)
        }
        assertThat(database.transactionDao().getById(aliceTxId)?.note).isEqualTo("Alice pending tx")

        // When Bob's remote membership list only contains remote-w-b, remote-w-a is demoted,
        // its realtime subscription stopped, and its cursor cleared without touching remote-w-b.
        val realtimeManager = mockk<SharedWalletRealtimeManager>(relaxed = true)
        val cursorStore = SharedPrefsSyncCursorStore(context)
        cursorStore.setCursorEpochMs("remote-w-a", fixedTimeMs)
        cursorStore.setCursorEpochMs("remote-w-b", fixedTimeMs)
        val repository = newSharedWalletRepository(gateway, processor, realtimeManager, cursorStore)

        val demoted = repository.cleanupRemovedSharedWallets(joinedRemoteIds = setOf("remote-w-b"))
        assertThat(demoted).isEqualTo(1)
        val demotedA = requireNotNull(database.walletDao().getById(walletAId))
        assertThat(demotedA.isShared).isFalse()
        assertThat(demotedA.sharedRole).isNull()
        assertThat(demotedA.syncStatus).isEqualTo(SyncStatus.LOCAL_ONLY.name)
        coVerify(exactly = 1) { realtimeManager.stopForWallet("remote-w-a") }
        coVerify(exactly = 0) { realtimeManager.stopForWallet("remote-w-b") }
        assertThat(cursorStore.getCursorEpochMs("remote-w-a")).isNull()
        assertThat(cursorStore.getCursorEpochMs("remote-w-b")).isEqualTo(fixedTimeMs)

        // Incoming remote row for Wallet B is scoped strictly to Wallet B (no leakage into Wallet A).
        val bobRemote = remoteDto(
            id = "remote-bob-tx-1",
            operationId = "op-bob-1",
            walletRemoteId = "remote-w-b",
            note = "Bob wallet B tx",
            updatedAt = Instant.fromEpochMilliseconds(fixedTimeMs + 5_000L).toString(),
        )
        processor.applyRemoteTransaction(bobRemote, walletBId)
        assertThat(database.transactionDao().observeByWallet(walletAId).first().map { it.note })
            .containsExactly("Alice pending tx")
        assertThat(database.transactionDao().observeByWallet(walletBId).first().map { it.note })
            .containsExactly("Bob wallet B tx")
        // Note: SyncOutboxEntity has no enqueuedByUserId column on origin/main (schema v12);
        // residual cross-account outbox ordering risk is documented in the PR description.
    }

    @Test
    fun processPending_skipsUnknownEntityTypeAndApplyRemoteNormalizesInvalidFields() = runTest {
        val walletId = insertSharedWallet(database, remoteId = "remote-norm-1", role = SharedWalletRole.OWNER)
        database.syncOutboxDao().upsert(
            SyncOutboxEntity(
                operationId = "op-unknown-type",
                entityType = "UNKNOWN_ENTITY",
                entityId = "1",
                walletRemoteId = "remote-norm-1",
                action = SyncOutboxEntity.ACTION_UPSERT,
                payloadJson = "{}",
                status = SyncOutboxEntity.STATUS_PENDING,
                createdAtEpochMs = fixedTimeMs,
                updatedAtEpochMs = fixedTimeMs,
            ),
        )
        val processor = newProcessor(database, ScriptedRemoteGateway(isAvailable = true))

        val processResult = processor.processPending()
        assertThat(processResult).isEqualTo(SyncProcessResult(syncedCount = 0, failedCount = 0, skippedCount = 1))
        assertThat(database.syncOutboxDao().getByOperationId("op-unknown-type")).isNotNull()

        val longNote = "x".repeat(Transaction.MAX_NOTE_LENGTH + 50)
        val malformed = RemoteSharedTransactionDto(
            id = "remote-malformed-1",
            operationId = "op-malformed-1",
            walletId = "remote-norm-1",
            createdBy = "uid-bob",
            createdByName = "Bob",
            type = "UNKNOWN_TYPE",
            amountMinor = 0L,
            categoryId = "NON_EXISTENT_CATEGORY",
            note = longNote,
            occurredAt = Instant.fromEpochMilliseconds(fixedTimeMs).toString(),
            updatedAt = Instant.fromEpochMilliseconds(fixedTimeMs).toString(),
        )
        val outcome = processor.applyRemoteTransaction(malformed, walletId)
        assertThat(outcome).isEqualTo(ConflictResolutionOutcome.INSERTED)

        val saved = requireNotNull(database.transactionDao().getByRemoteId("remote-malformed-1"))
        assertThat(saved.type).isEqualTo(TransactionType.EXPENSE.name)
        assertThat(saved.amountCents).isEqualTo(1L)
        assertThat(saved.category).isEqualTo(Category.OTHER.id)
        assertThat(saved.note).hasLength(Transaction.MAX_NOTE_LENGTH)
    }

    private fun openFileDb(file: File): NotePayDatabase =
        Room.databaseBuilder(context, NotePayDatabase::class.java, file.absolutePath)
            .allowMainThreadQueries()
            .build()

    private fun deleteDbFiles(file: File) {
        file.delete()
        File("${file.absolutePath}-wal").delete()
        File("${file.absolutePath}-shm").delete()
    }

    private suspend fun insertSharedWallet(
        db: NotePayDatabase,
        remoteId: String,
        role: SharedWalletRole,
    ): Long = db.walletDao().upsert(
        WalletEntity(
            name = "Shared $remoteId",
            initialBalanceCents = 0L,
            iconKey = "bank",
            colorKey = "primary",
            createdAt = fixedTimeMs,
            purpose = "SHARED",
            remoteId = remoteId,
            isShared = true,
            sharedRole = role.name,
            syncStatus = SyncStatus.SYNCED.name,
            updatedAtEpochMs = fixedTimeMs,
        ),
    )

    private fun newProcessor(
        db: NotePayDatabase,
        gateway: SharedTransactionRemoteGateway,
    ): SyncOutboxProcessor = SyncOutboxProcessor(
        outboxDao = db.syncOutboxDao(),
        transactionDao = db.transactionDao(),
        remoteGateway = gateway,
        json = json,
        nowEpochMs = { fixedTimeMs },
        database = db,
    )

    private fun newCoordinator(outboxProcessor: SyncOutboxProcessor): SharedWalletSyncCoordinator {
        val authRepo = object : AuthRepository {
            override fun observeAuthState(): Flow<AuthUser?> = flowOf(currentUser)
            override val currentUser: AuthUser? get() = this@SharedWalletSyncEdgeCasesTest.currentUser
            override suspend fun signInWithGoogle(idToken: String, rawNonce: String?): Result<AuthUser> =
                Result.failure(UnsupportedOperationException())
            override suspend fun signOut(): Result<Unit> = Result.success(Unit)
        }
        val supabaseProvider = object : SupabaseClientProvider(json) {
            override val isConfigured: Boolean = false
            override val client: SupabaseClient? = null
        }
        return SharedWalletSyncCoordinator(
            context = context,
            outboxProcessor = outboxProcessor,
            transactionDao = database.transactionDao(),
            transactionMapper = transactionMapper,
            authRepository = authRepo,
            supabaseClientProvider = supabaseProvider,
            database = database,
        )
    }

    private fun newSharedWalletRepository(
        gateway: SharedTransactionRemoteGateway,
        outboxProcessor: SyncOutboxProcessor,
        realtimeManager: SharedWalletRealtimeManager,
        cursorStore: SharedPrefsSyncCursorStore,
    ): SharedWalletRepositoryImpl {
        val supabaseProvider = object : SupabaseClientProvider(json) {
            override val isConfigured: Boolean = false
            override val client: SupabaseClient? = null
        }
        val authRepo = object : AuthRepository {
            override fun observeAuthState(): Flow<AuthUser?> = flowOf(currentUser)
            override val currentUser: AuthUser? get() = this@SharedWalletSyncEdgeCasesTest.currentUser
            override suspend fun signInWithGoogle(idToken: String, rawNonce: String?): Result<AuthUser> =
                Result.failure(UnsupportedOperationException())
            override suspend fun signOut(): Result<Unit> = Result.success(Unit)
        }
        return SharedWalletRepositoryImpl(
            clientProvider = supabaseProvider,
            remoteGateway = gateway,
            outboxProcessor = outboxProcessor,
            realtimeManager = realtimeManager,
            walletDao = database.walletDao(),
            syncOutboxDao = database.syncOutboxDao(),
            walletMapper = walletMapper,
            authRepository = authRepo,
            database = database,
            cursorStore = cursorStore,
            ioDispatcher = Dispatchers.Unconfined,
        )
    }

    private fun sampleEntity(
        walletId: Long,
        amountCents: Long,
        note: String,
        operationId: String?,
        syncStatus: String,
        remoteId: String? = null,
        createdByUserId: String? = "uid-alice",
        updatedAtEpochMs: Long = fixedTimeMs,
        deletedAtEpochMs: Long? = null,
    ): TransactionEntity = TransactionEntity(
        amountCents = amountCents,
        type = TransactionType.EXPENSE.name,
        category = Category.FOOD.id,
        note = note,
        occurredAt = fixedTimeMs,
        walletId = walletId,
        createdAt = fixedTimeMs,
        remoteId = remoteId,
        operationId = operationId,
        syncStatus = syncStatus,
        createdByUserId = createdByUserId,
        createdByName = "Alice",
        updatedAtEpochMs = updatedAtEpochMs,
        deletedAtEpochMs = deletedAtEpochMs,
    )

    private fun remoteDto(
        id: String,
        operationId: String,
        walletRemoteId: String,
        note: String,
        updatedAt: String?,
        deletedAt: String? = null,
    ): RemoteSharedTransactionDto = RemoteSharedTransactionDto(
        id = id,
        operationId = operationId,
        walletId = walletRemoteId,
        createdBy = "uid-bob",
        createdByName = "Bob",
        type = TransactionType.EXPENSE.name,
        amountMinor = 50_000_00L,
        categoryId = Category.FOOD.id,
        note = note,
        occurredAt = Instant.fromEpochMilliseconds(fixedTimeMs).toString(),
        updatedAt = updatedAt,
        deletedAt = deletedAt,
    )

    private class ScriptedRemoteGateway(
        override val isAvailable: Boolean,
        private val alwaysThrow: Throwable? = null,
        private val onUpsert: suspend (RemoteSharedTransactionDto, Int) -> Unit = { _, _ -> },
    ) : SharedTransactionRemoteGateway {
        val upsertedPayloads = mutableListOf<RemoteSharedTransactionDto>()
        var attemptCount = 0

        override suspend fun upsertTransaction(payload: RemoteSharedTransactionDto): RemoteSharedTransactionDto {
            val currentAttempt = attemptCount++
            onUpsert(payload, currentAttempt)
            alwaysThrow?.let { throw it }
            upsertedPayloads += payload
            return payload.copy(
                id = payload.id ?: "remote-${payload.operationId}",
                createdBy = "uid-alice",
                updatedAt = payload.updatedAt,
            )
        }

        override suspend fun fetchTransactions(walletRemoteId: String): List<RemoteSharedTransactionDto> = emptyList()
    }
}
