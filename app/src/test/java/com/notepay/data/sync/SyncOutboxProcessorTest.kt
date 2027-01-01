package com.notepay.data.sync

import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.entity.BillSplitEntity
import com.notepay.data.local.entity.DebtEntity
import com.notepay.data.local.entity.DebtPaymentEntity
import com.notepay.data.local.entity.SyncOutboxEntity
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import com.notepay.data.remote.supabase.SharedTransactionRemoteGateway
import com.notepay.data.remote.supabase.dto.RemoteSharedTransactionDto
import com.notepay.domain.model.SyncStatus
import com.notepay.domain.repository.SharedWalletLedgerConflictException
import com.notepay.domain.shared.SharedWalletPermissionDeniedException
import com.notepay.domain.shared.SharedWalletSessionRequiredException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.UUID
import kotlin.test.assertFailsWith
import kotlin.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class SyncOutboxProcessorTest {

    private lateinit var database: NotePayDatabase
    private var fixedTimeMs = 1_760_000_000_000L
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            NotePayDatabase::class.java,
        )
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        database.close()
    }

    private suspend fun insertSharedWallet(remoteId: String = "wallet-uuid-1"): Long =
        database.walletDao().upsert(
            WalletEntity(
                name = "Ví gia đình",
                initialBalanceCents = 0L,
                iconKey = "bank",
                colorKey = "primary",
                createdAt = 1_000L,
                purpose = "SHARED",
                remoteId = remoteId,
                isShared = true,
                sharedRole = "OWNER",
                syncStatus = SyncStatus.SYNCED.name,
            ),
        )

    private fun newProcessor(gateway: SharedTransactionRemoteGateway): SyncOutboxProcessor =
        SyncOutboxProcessor(
            outboxDao = database.syncOutboxDao(),
            transactionDao = database.transactionDao(),
            remoteGateway = gateway,
            json = json,
            nowEpochMs = { fixedTimeMs },
            database = database,
        )

    @Test
    fun incomingMutationKeepsLinkedRepaymentAndReconciliationFinancialIdentity() = runTest {
        val walletId = insertSharedWallet()
        val linked = TransactionEntity(
            amountCents = 500L, type = "INCOME", category = "INCOME_OTHER", note = "Synthetic payment",
            occurredAt = fixedTimeMs, walletId = walletId, createdAt = fixedTimeMs, remoteId = "remote-repayment",
            operationId = "op-repayment", syncStatus = SyncStatus.SYNCED.name, updatedAtEpochMs = fixedTimeMs,
        )
        val repaymentId = database.transactionDao().upsert(linked)
        val debtId = database.debtDao().insertDebt(
            DebtEntity(personName = "Synthetic", type = "LEND", originalAmountCents = 1_000L, walletId = walletId, createdAt = fixedTimeMs),
        )
        val payment = DebtPaymentEntity(debtId = debtId, amountCents = 500L, walletId = walletId,
            paidAt = fixedTimeMs, transactionId = repaymentId)
        val paymentId = database.debtDao().insertPayment(payment)
        val processor = newProcessor(FakeRemoteGateway(isAvailable = true))
        val update = RemoteSharedTransactionDto(
            id = "remote-repayment", operationId = "op-repayment", walletId = "wallet-uuid-1",
            type = "INCOME", amountMinor = 500L, categoryId = "INCOME_OTHER", note = "Updated memo",
            occurredAt = Instant.fromEpochMilliseconds(fixedTimeMs).toString(),
            updatedAt = Instant.fromEpochMilliseconds(fixedTimeMs + 1L).toString(),
        )
        val blockedUpdates = listOf(
            update.copy(amountMinor = 499L),
            update.copy(type = "EXPENSE"),
            update.copy(deletedAt = update.updatedAt),
            update.copy(walletId = "other-wallet"),
        )
        for (blocked in blockedUpdates) {
            assertFailsWith<SharedWalletLedgerConflictException> { processor.applyRemoteTransaction(blocked, walletId) }
        }
        assertFailsWith<SharedWalletLedgerConflictException> {
            processor.applyRemoteDelete("remote-repayment", "wallet-uuid-1", walletId)
        }
        assertThat(database.transactionDao().getById(repaymentId)).isEqualTo(linked.copy(id = repaymentId))
        assertThat(database.debtDao().getPaymentById(paymentId)).isEqualTo(payment.copy(id = paymentId))
        assertThat(processor.applyRemoteTransaction(update, walletId)).isEqualTo(ConflictResolutionOutcome.UPDATED_FROM_REMOTE)
        assertThat(database.transactionDao().getById(repaymentId)?.note).isEqualTo("Updated memo")

        val parentId = database.transactionDao().upsert(
            linked.copy(remoteId = "expense", operationId = "expense-op", type = "EXPENSE", amountCents = 700L),
        )
        val billIncome = linked.copy(remoteId = "reimbursement", operationId = "reimbursement-op")
        val billIncomeId = database.transactionDao().upsert(billIncome)
        database.billSplitDao().upsert(
            BillSplitEntity(transactionId = parentId, debtorName = "Synthetic", amountCents = 500L,
                isPaid = true, paidAt = fixedTimeMs, memoCode = "synthetic", createdAt = fixedTimeMs,
                reconciliationTxId = billIncomeId),
        )
        assertFailsWith<SharedWalletLedgerConflictException> {
            processor.applyRemoteTransaction(update.copy(id = "reimbursement", operationId = "reimbursement-op", amountMinor = 600L), walletId)
        }
        assertFailsWith<SharedWalletLedgerConflictException> {
            processor.applyRemoteDelete("reimbursement", "wallet-uuid-1", walletId)
        }
        assertThat(database.transactionDao().getById(billIncomeId)).isEqualTo(billIncome.copy(id = billIncomeId))
    }

    @Test
    fun remoteEventCannotMoveTransferLegToAnotherWallet() = runTest {
        val walletA = insertSharedWallet()
        val walletB = insertSharedWallet("wallet-uuid-2")
        val leg = TransactionEntity(
            amountCents = 500L, type = "EXPENSE", category = "OTHER", note = "Synthetic transfer leg",
            occurredAt = fixedTimeMs, walletId = walletA, createdAt = fixedTimeMs, remoteId = "remote-leg",
            operationId = "op-leg", isInternalTransfer = true, transferGroupId = "synthetic-pair",
            syncStatus = SyncStatus.SYNCED.name, updatedAtEpochMs = fixedTimeMs,
        )
        val legId = database.transactionDao().upsert(leg)
        val processor = newProcessor(FakeRemoteGateway(isAvailable = true))
        val update = RemoteSharedTransactionDto(
            id = "remote-leg", operationId = "op-leg", walletId = "wallet-uuid-2",
            type = "EXPENSE", amountMinor = 500L, categoryId = "OTHER", note = "Wrong wallet",
            occurredAt = Instant.fromEpochMilliseconds(fixedTimeMs).toString(),
            updatedAt = Instant.fromEpochMilliseconds(fixedTimeMs + 1L).toString(),
        )

        assertFailsWith<SharedWalletLedgerConflictException> { processor.applyRemoteTransaction(update, walletB) }
        assertFailsWith<SharedWalletLedgerConflictException> { processor.applyRemoteDelete("remote-leg", "wallet-uuid-2", walletB) }
        assertThat(database.transactionDao().getById(legId)).isEqualTo(leg.copy(id = legId))
        assertThat(database.transactionDao().observeByWallet(walletB).first()).isEmpty()
    }

    @Test
    fun incomingRemoteAndOperationIdsMustIdentifyTheSameRow() = runTest {
        val walletId = insertSharedWallet()
        val first = TransactionEntity(
            amountCents = 500L, type = "EXPENSE", category = "OTHER", note = "One",
            occurredAt = fixedTimeMs, walletId = walletId, createdAt = fixedTimeMs,
            remoteId = "remote-one", operationId = "op-one", syncStatus = SyncStatus.SYNCED.name,
        )
        val second = first.copy(remoteId = "remote-two", operationId = "op-two", note = "Two")
        val firstId = database.transactionDao().upsert(first)
        val secondId = database.transactionDao().upsert(second)
        val processor = newProcessor(FakeRemoteGateway(isAvailable = true))
        val incoming = RemoteSharedTransactionDto(
            id = "remote-new", operationId = "op-one", walletId = "wallet-uuid-1",
            type = "EXPENSE", amountMinor = 800L, categoryId = "OTHER", note = "Wrong identity",
            occurredAt = Instant.fromEpochMilliseconds(fixedTimeMs).toString(),
            updatedAt = Instant.fromEpochMilliseconds(fixedTimeMs + 1L).toString(),
        )

        assertFailsWith<SharedWalletLedgerConflictException> { processor.applyRemoteTransaction(incoming, walletId) }
        assertFailsWith<SharedWalletLedgerConflictException> {
            processor.applyRemoteTransaction(incoming.copy(id = "remote-two"), walletId)
        }
        assertThat(database.transactionDao().getAll()).containsExactly(first.copy(id = firstId), second.copy(id = secondId))
    }

    @Test
    fun hardDeletePreservesPendingAndFailedTransactionsAndUnfinishedOutbox() = runTest {
        val walletId = insertSharedWallet()
        val processor = newProcessor(FakeRemoteGateway(isAvailable = false))
        val synced = TransactionEntity(
            amountCents = 500L, type = "EXPENSE", category = "OTHER", note = "Synthetic local change",
            occurredAt = fixedTimeMs, walletId = walletId, createdAt = fixedTimeMs,
            remoteId = "remote-synced", operationId = "op-synced", syncStatus = SyncStatus.SYNCED.name,
            updatedAtEpochMs = fixedTimeMs - 1L,
        )
        val queued = synced.copy(remoteId = "remote-queued", operationId = "op-queued")
        val queuedId = database.transactionDao().upsert(queued)
        processor.enqueueTransactionUpsert("wallet-uuid-1", queued.copy(id = queuedId))
        val pendingOutbox = database.syncOutboxDao().getAll()
        val expected = listOf(
            requireNotNull(database.transactionDao().getById(queuedId)),
            synced.copy(remoteId = "remote-pending", operationId = "op-pending", syncStatus = SyncStatus.PENDING.name),
            synced.copy(remoteId = "remote-failed", operationId = "op-failed", syncStatus = SyncStatus.FAILED.name),
        )
        for (transaction in expected) {
            val id = transaction.id.takeIf { it > 0L } ?: database.transactionDao().upsert(transaction)
            assertFailsWith<SharedWalletLedgerConflictException> {
                processor.applyRemoteDelete(requireNotNull(transaction.remoteId), "wallet-uuid-1", walletId)
            }
            assertThat(database.transactionDao().getById(id)).isEqualTo(transaction.copy(id = id))
        }
        assertThat(pendingOutbox).hasSize(1)
        assertThat(database.syncOutboxDao().getAll()).isEqualTo(pendingOutbox)

        val syncedId = database.transactionDao().upsert(synced)
        processor.applyRemoteDelete("remote-synced", "wallet-uuid-1", walletId)
        assertThat(database.transactionDao().getById(syncedId)?.deletedAtEpochMs).isEqualTo(fixedTimeMs)
    }

    @Test
    fun `offline enqueue creates pending outbox item and skips sync while offline`() = runTest {
        val walletId = insertSharedWallet()
        val opId = UUID.randomUUID().toString()
        val txId = database.transactionDao().upsert(
            TransactionEntity(
                amountCents = 45_000_00L,
                type = "EXPENSE",
                category = "FOOD",
                note = "Bún bò sáng",
                occurredAt = fixedTimeMs,
                walletId = walletId,
                createdAt = fixedTimeMs,
                operationId = opId,
                syncStatus = SyncStatus.PENDING.name,
                createdByUserId = "uid-1",
                createdByName = "Thịnh",
                updatedAtEpochMs = fixedTimeMs,
            ),
        )
        val savedTx = database.transactionDao().getById(txId)!!
        val offlineGateway = FakeRemoteGateway(isAvailable = false)
        val processor = newProcessor(offlineGateway)

        val enqueuedOpId = processor.enqueueTransactionUpsert("wallet-uuid-1", savedTx)
        val outboxRow = database.syncOutboxDao().getByOperationId(enqueuedOpId)
        assertThat(outboxRow).isNotNull()
        assertThat(outboxRow!!.status).isEqualTo(SyncOutboxEntity.STATUS_PENDING)
        assertThat(database.syncOutboxDao().observePendingCount().first()).isEqualTo(1)

        val result = processor.processPending()
        assertThat(result.skippedCount).isEqualTo(1)
        assertThat(result.syncedCount).isEqualTo(0)
        assertThat(offlineGateway.upsertedPayloads).isEmpty()
    }

    @Test
    fun `online retry transitions failed item to synced and updates local tx remoteId`() = runTest {
        val walletId = insertSharedWallet()
        val opId = UUID.randomUUID().toString()
        val txId = database.transactionDao().upsert(
            TransactionEntity(
                amountCents = 120_000_00L,
                type = "EXPENSE",
                category = "SHOPPING",
                note = "Mua đồ siêu thị",
                occurredAt = fixedTimeMs,
                walletId = walletId,
                createdAt = fixedTimeMs,
                operationId = opId,
                syncStatus = SyncStatus.PENDING.name,
                createdByUserId = "uid-1",
                createdByName = "Thịnh",
                updatedAtEpochMs = fixedTimeMs,
            ),
        )
        val savedTx = database.transactionDao().getById(txId)!!
        val gateway = FakeRemoteGateway(isAvailable = true, failNextAttempts = 1)
        val processor = newProcessor(gateway)

        processor.enqueueTransactionUpsert("wallet-uuid-1", savedTx)

        // Attempt 1: transient network failure -> retry_count = 1, status = FAILED
        val firstPass = processor.processPending()
        assertThat(firstPass.failedCount).isEqualTo(1)
        assertThat(firstPass.syncedCount).isEqualTo(0)
        val failedRow = database.syncOutboxDao().getByOperationId(opId)!!
        assertThat(failedRow.status).isEqualTo(SyncOutboxEntity.STATUS_FAILED)
        assertThat(failedRow.retryCount).isEqualTo(1)
        assertThat(failedRow.lastError).isEqualTo(SyncOutboxEntity.ERROR_PUSH_FAILED)
        assertThat(database.transactionDao().getById(txId)?.syncStatus).isEqualTo(SyncStatus.FAILED.name)

        // Attempt 2: online recovery -> status = SYNCED (purged), local tx gets remoteId + SYNCED
        fixedTimeMs += 5_000L
        val secondPass = processor.processPending()
        assertThat(secondPass.syncedCount).isEqualTo(1)
        assertThat(secondPass.failedCount).isEqualTo(0)
        assertThat(database.syncOutboxDao().getByOperationId(opId)).isNull()

        val syncedLocal = database.transactionDao().getById(txId)!!
        assertThat(syncedLocal.remoteId).isEqualTo("remote-$opId")
        assertThat(syncedLocal.syncStatus).isEqualTo(SyncStatus.SYNCED.name)
    }

    @Test
    fun `expired session retains pending operation and retry budget`() = runTest {
        val tx = queueFixtureTransaction()
        val gateway = BlockingGateway(SharedWalletSessionRequiredException())
        val processor = newProcessor(gateway)
        processor.enqueueTransactionUpsert("wallet-uuid-1", tx)
        val initial = database.syncOutboxDao().getByOperationId(tx.operationId.orEmpty())

        assertFailsWith<SharedWalletSessionRequiredException> { processor.processPending() }
        assertThat(gateway.calls).isEqualTo(1)
        assertThat(database.syncOutboxDao().getByOperationId(tx.operationId.orEmpty())).isEqualTo(initial)
        assertThat(database.transactionDao().getById(tx.id)?.syncStatus).isEqualTo(SyncStatus.PENDING.name)
    }

    @Test
    fun `revoked permission blocks automatic retries but explicit retry preserves operation identity`() = runTest {
        val tx = queueFixtureTransaction()
        val gateway = BlockingGateway(SharedWalletPermissionDeniedException("Synthetic denial"))
        val processor = newProcessor(gateway)
        val opId = processor.enqueueTransactionUpsert("wallet-uuid-1", tx)

        assertThat(processor.processPending().failedCount).isEqualTo(1)
        assertThat(processor.processPending().failedCount).isEqualTo(0)
        assertThat(gateway.calls).isEqualTo(1)
        val blocked = requireNotNull(database.syncOutboxDao().getByOperationId(opId))
        assertThat(blocked.retryCount).isEqualTo(1)
        assertThat(blocked.lastError).isEqualTo(SyncOutboxEntity.ERROR_PERMISSION_DENIED)
        assertThat(database.transactionDao().getById(tx.id)?.syncStatus).isEqualTo(SyncStatus.FAILED.name)
        assertThat(database.syncOutboxDao().getBacklog(5).retryableCount).isEqualTo(0)

        gateway.error = null
        val current = requireNotNull(database.transactionDao().getById(tx.id))
        assertThat(processor.enqueueTransactionUpsert("wallet-uuid-1", current)).isEqualTo(opId)
        assertThat(processor.processPending().syncedCount).isEqualTo(1)
        assertThat(processor.processPending().syncedCount).isEqualTo(0)
        assertThat(gateway.calls).isEqualTo(2)
        assertThat(database.syncOutboxDao().getBacklog(5).pendingCount).isEqualTo(0)
        assertThat(database.transactionDao().getById(tx.id)?.remoteId).isEqualTo("remote-$opId")
    }

    private suspend fun queueFixtureTransaction(): TransactionEntity {
        val walletId = insertSharedWallet()
        val id = database.transactionDao().upsert(
            TransactionEntity(
                amountCents = 10_000L,
                type = "EXPENSE",
                category = "FOOD",
                note = "",
                occurredAt = fixedTimeMs,
                walletId = walletId,
                createdAt = fixedTimeMs,
                operationId = UUID.randomUUID().toString(),
                syncStatus = SyncStatus.PENDING.name,
                updatedAtEpochMs = fixedTimeMs,
            ),
        )
        return requireNotNull(database.transactionDao().getById(id))
    }

    private class BlockingGateway(var error: Exception?) : SharedTransactionRemoteGateway {
        override val isAvailable = true
        var calls = 0
            private set

        override suspend fun upsertTransaction(payload: RemoteSharedTransactionDto): RemoteSharedTransactionDto {
            calls++
            error?.let { throw it }
            return payload.copy(id = "remote-${payload.operationId}")
        }

        override suspend fun fetchTransactions(walletRemoteId: String): List<RemoteSharedTransactionDto> = emptyList()
    }

    @Test
    fun `idempotent dedup re-enqueue uses same operationId and prevents duplicate local transactions`() = runTest {
        val walletId = insertSharedWallet()
        val opId = UUID.randomUUID().toString()
        val txId = database.transactionDao().upsert(
            TransactionEntity(
                amountCents = 80_000_00L,
                type = "EXPENSE",
                category = "TRANSPORT",
                note = "Đổ xăng",
                occurredAt = fixedTimeMs,
                walletId = walletId,
                createdAt = fixedTimeMs,
                operationId = opId,
                syncStatus = SyncStatus.PENDING.name,
                updatedAtEpochMs = fixedTimeMs,
            ),
        )
        val savedTx = database.transactionDao().getById(txId)!!
        val gateway = FakeRemoteGateway(isAvailable = true)
        val processor = newProcessor(gateway)

        processor.enqueueTransactionUpsert("wallet-uuid-1", savedTx)
        processor.enqueueTransactionUpsert("wallet-uuid-1", savedTx)
        assertThat(database.syncOutboxDao().getAll()).hasSize(1)

        processor.processPending()
        assertThat(gateway.upsertedPayloads).hasSize(1)
        assertThat(gateway.upsertedPayloads.single().operationId).isEqualTo(opId)

        // Applying remote echo of same operationId updates in place without duplicating row.
        val echo = gateway.upsertedPayloads.single().copy(
            id = "remote-$opId",
            updatedAt = "2025-10-15T12:00:00Z",
        )
        val outcome = processor.applyRemoteTransaction(echo, walletId)
        assertThat(outcome).isEqualTo(ConflictResolutionOutcome.UPDATED_FROM_REMOTE)
        assertThat(database.transactionDao().observeByWallet(walletId).first()).hasSize(1)
    }

    @Test
    fun `last write wins keeps newer local edit and applies newer remote edit plus soft delete`() = runTest {
        val walletId = insertSharedWallet()
        val opId = UUID.randomUUID().toString()
        val localUpdatedMs = 1_760_000_010_000L // newer
        val olderRemoteIso = "2025-10-01T00:00:00Z" // ~1759276800000 < 1760000010000
        val newerRemoteIso = "2025-11-22T05:00:00Z" // > 1760000010000

        val txId = database.transactionDao().upsert(
            TransactionEntity(
                amountCents = 100_000_00L,
                type = "EXPENSE",
                category = "FOOD",
                note = "Bản sửa mới hơn ở máy",
                occurredAt = fixedTimeMs,
                walletId = walletId,
                createdAt = fixedTimeMs,
                remoteId = "remote-lww-1",
                operationId = opId,
                syncStatus = SyncStatus.PENDING.name,
                createdByName = "Thịnh",
                updatedAtEpochMs = localUpdatedMs,
            ),
        )

        val processor = newProcessor(FakeRemoteGateway(isAvailable = true))

        // 1. Stale remote payload -> keep local newer copy
        val staleRemote = RemoteSharedTransactionDto(
            id = "remote-lww-1",
            operationId = opId,
            walletId = "wallet-uuid-1",
            createdBy = "uid-2",
            createdByName = "An",
            type = "EXPENSE",
            amountMinor = 999_000_00L,
            categoryId = "FOOD",
            note = "Bản cũ từ cloud",
            occurredAt = olderRemoteIso,
            updatedAt = olderRemoteIso,
        )
        val kept = processor.applyRemoteTransaction(staleRemote, walletId)
        assertThat(kept).isEqualTo(ConflictResolutionOutcome.KEPT_LOCAL_NEWER)
        assertThat(database.transactionDao().getById(txId)!!.note).isEqualTo("Bản sửa mới hơn ở máy")

        // 2. Newer remote payload -> overwrite local
        val freshRemote = staleRemote.copy(
            note = "Cơm gia đình (đã sửa bởi An)",
            amountMinor = 150_000_00L,
            updatedAt = newerRemoteIso,
        )
        val updated = processor.applyRemoteTransaction(freshRemote, walletId)
        assertThat(updated).isEqualTo(ConflictResolutionOutcome.UPDATED_FROM_REMOTE)
        val localAfterUpdate = database.transactionDao().getById(txId)!!
        assertThat(localAfterUpdate.note).isEqualTo("Cơm gia đình (đã sửa bởi An)")
        assertThat(localAfterUpdate.amountCents).isEqualTo(150_000_00L)

        // 3. Remote soft delete -> marks deletedAtEpochMs and excludes from active observeByWallet
        val softDeletedRemote = freshRemote.copy(
            updatedAt = "2025-11-22T06:00:00Z",
            deletedAt = "2025-11-22T06:00:00Z",
        )
        val deletedOutcome = processor.applyRemoteTransaction(softDeletedRemote, walletId)
        assertThat(deletedOutcome).isEqualTo(ConflictResolutionOutcome.SOFT_DELETED)
        assertThat(database.transactionDao().observeByWallet(walletId).first()).isEmpty()
    }

    @Test
    fun `pending local row with different operationId is protected from remote overwrite`() = runTest {
        val walletId = insertSharedWallet()
        val txId = database.transactionDao().upsert(
            TransactionEntity(
                amountCents = 75_000_00L,
                type = "EXPENSE",
                category = "FOOD",
                note = "Local pending edit",
                occurredAt = fixedTimeMs,
                walletId = walletId,
                createdAt = fixedTimeMs,
                remoteId = "remote-pending-1",
                operationId = "local-op-1",
                syncStatus = SyncStatus.PENDING.name,
                updatedAtEpochMs = fixedTimeMs,
            ),
        )
        val processor = newProcessor(FakeRemoteGateway(isAvailable = true))

        val incomingRemote = RemoteSharedTransactionDto(
            id = "remote-pending-1",
            operationId = "remote-op-different",
            walletId = "wallet-uuid-1",
            createdBy = "uid-2",
            createdByName = "An",
            type = "EXPENSE",
            amountMinor = 99_000_00L,
            categoryId = "SHOPPING",
            note = "Remote overwrite attempt",
            occurredAt = "2026-01-01T00:00:00Z",
            updatedAt = "2026-01-01T00:00:00Z",
        )

        val outcome = processor.applyRemoteTransaction(incomingRemote, walletId)

        assertThat(outcome).isEqualTo(ConflictResolutionOutcome.KEPT_LOCAL_NEWER)
        val local = database.transactionDao().getById(txId)!!
        assertThat(local.note).isEqualTo("Local pending edit")
        assertThat(local.operationId).isEqualTo("local-op-1")
        assertThat(local.syncStatus).isEqualTo(SyncStatus.PENDING.name)
    }

    @Test
    fun `concurrent processPending and applyRemoteTransaction are serialized by syncMutex`() = runTest {
        val walletId = insertSharedWallet()
        val opId = UUID.randomUUID().toString()
        val txId = database.transactionDao().upsert(
            TransactionEntity(
                amountCents = 60_000_00L,
                type = "EXPENSE",
                category = "FOOD",
                note = "Shared lunch",
                occurredAt = fixedTimeMs,
                walletId = walletId,
                createdAt = fixedTimeMs,
                operationId = opId,
                syncStatus = SyncStatus.PENDING.name,
                updatedAtEpochMs = fixedTimeMs,
            ),
        )
        val enteredGateway = CompletableDeferred<Unit>()
        val releaseGateway = CompletableDeferred<Unit>()
        val gateway = FakeRemoteGateway(isAvailable = true) {
            enteredGateway.complete(Unit)
            releaseGateway.await()
        }
        val processor = newProcessor(gateway)
        processor.enqueueTransactionUpsert("wallet-uuid-1", database.transactionDao().getById(txId)!!)

        val processing = async(start = CoroutineStart.UNDISPATCHED) { processor.processPending() }
        enteredGateway.await()

        val remoteEcho = RemoteSharedTransactionDto(
            id = "remote-$opId",
            operationId = opId,
            walletId = "wallet-uuid-1",
            createdBy = "uid-1",
            createdByName = "Thịnh",
            type = "EXPENSE",
            amountMinor = 60_000_00L,
            categoryId = "FOOD",
            note = "Shared lunch",
            occurredAt = "2025-10-15T12:00:00Z",
            updatedAt = "2025-10-15T12:00:00Z",
        )
        val applying = async(start = CoroutineStart.UNDISPATCHED) {
            processor.applyRemoteTransaction(remoteEcho, walletId)
        }
        assertThat(applying.isCompleted).isFalse()

        releaseGateway.complete(Unit)
        val syncResult = processing.await()
        val applyOutcome = applying.await()

        assertThat(syncResult.syncedCount).isEqualTo(1)
        assertThat(applyOutcome).isEqualTo(ConflictResolutionOutcome.UPDATED_FROM_REMOTE)
        val rows = database.transactionDao().observeByWallet(walletId).first()
        assertThat(rows).hasSize(1)
        assertThat(rows.single().remoteId).isEqualTo("remote-$opId")
        assertThat(rows.single().syncStatus).isEqualTo(SyncStatus.SYNCED.name)
    }

    @Test
    fun `remote echo preserves local isInternalTransfer and transferGroupId`() = runTest {
        val walletId = insertSharedWallet()
        val opId = UUID.randomUUID().toString()
        val txId = database.transactionDao().upsert(
            TransactionEntity(
                amountCents = 250_000_00L,
                type = "EXPENSE",
                category = "OTHER",
                note = "Transfer out",
                occurredAt = fixedTimeMs,
                walletId = walletId,
                createdAt = fixedTimeMs,
                isInternalTransfer = true,
                transferGroupId = "transfer-grp-1",
                remoteId = "remote-transfer-1",
                operationId = opId,
                syncStatus = SyncStatus.SYNCED.name,
                updatedAtEpochMs = fixedTimeMs,
            ),
        )
        val processor = newProcessor(FakeRemoteGateway(isAvailable = true))

        val echo = RemoteSharedTransactionDto(
            id = "remote-transfer-1",
            operationId = opId,
            walletId = "wallet-uuid-1",
            createdBy = "uid-1",
            createdByName = "Thịnh",
            type = "EXPENSE",
            amountMinor = 250_000_00L,
            categoryId = "OTHER",
            note = "Transfer out",
            occurredAt = "2025-10-15T12:00:00Z",
            updatedAt = "2025-10-15T12:05:00Z",
        )

        val outcome = processor.applyRemoteTransaction(echo, walletId)

        assertThat(outcome).isEqualTo(ConflictResolutionOutcome.UPDATED_FROM_REMOTE)
        val local = database.transactionDao().getById(txId)!!
        assertThat(local.isInternalTransfer).isTrue()
        assertThat(local.transferGroupId).isEqualTo("transfer-grp-1")
    }

    private class FakeRemoteGateway(
        override val isAvailable: Boolean,
        private var failNextAttempts: Int = 0,
        private val beforeUpsert: suspend () -> Unit = {},
    ) : SharedTransactionRemoteGateway {
        val upsertedPayloads = mutableListOf<RemoteSharedTransactionDto>()

        override suspend fun upsertTransaction(payload: RemoteSharedTransactionDto): RemoteSharedTransactionDto {
            beforeUpsert()
            if (failNextAttempts > 0) {
                failNextAttempts--
                throw IOException("Network timeout")
            }
            upsertedPayloads += payload
            return payload.copy(
                id = payload.id ?: "remote-${payload.operationId}",
                createdBy = "uid-1",
                updatedAt = "2025-10-15T12:00:00Z",
            )
        }

        override suspend fun fetchTransactions(walletRemoteId: String): List<RemoteSharedTransactionDto> = emptyList()
    }
}
