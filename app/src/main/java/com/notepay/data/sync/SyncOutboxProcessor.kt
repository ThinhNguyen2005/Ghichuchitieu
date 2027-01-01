package com.notepay.data.sync

import androidx.room.withTransaction
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.dao.SyncOutboxDao
import com.notepay.data.local.dao.TransactionDao
import com.notepay.data.local.entity.SyncOutboxEntity
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.remote.supabase.SharedTransactionRemoteGateway
import com.notepay.data.remote.supabase.dto.OutboxTransactionPayload
import com.notepay.data.remote.supabase.dto.RemoteSharedTransactionDto
import com.notepay.domain.model.Category
import com.notepay.domain.model.SyncStatus
import com.notepay.domain.model.TransactionType
import com.notepay.domain.model.Wallet
import com.notepay.domain.repository.SharedWalletLedgerConflictException
import com.notepay.domain.shared.SharedWalletPermissionDeniedException
import com.notepay.domain.shared.SharedWalletSessionRequiredException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Instant

data class SyncProcessResult(
    val syncedCount: Int = 0,
    val failedCount: Int = 0,
    val skippedCount: Int = 0,
)

enum class ConflictResolutionOutcome {
    INSERTED,
    UPDATED_FROM_REMOTE,
    KEPT_LOCAL_NEWER,
    SOFT_DELETED,
}

/**
 * Offline-first outbox engine with idempotent `operation_id` deduplication
 * and Last-Write-Wins (LWW) timestamp conflict resolution.
 */
@Singleton
class SyncOutboxProcessor internal constructor(
    private val outboxDao: SyncOutboxDao,
    private val transactionDao: TransactionDao,
    private val remoteGateway: SharedTransactionRemoteGateway,
    private val json: Json,
    private val nowEpochMs: () -> Long,
    private val database: NotePayDatabase? = null,
) {
    private val syncMutex = Mutex()

    @Inject
    constructor(
        outboxDao: SyncOutboxDao,
        transactionDao: TransactionDao,
        remoteGateway: SharedTransactionRemoteGateway,
        json: Json,
        database: NotePayDatabase,
    ) : this(outboxDao, transactionDao, remoteGateway, json, { System.currentTimeMillis() }, database)

    internal fun currentEpochMs(): Long = nowEpochMs()

    suspend fun enqueueTransactionUpsert(
        walletRemoteId: String,
        transaction: TransactionEntity,
    ): String {
        val opId = transaction.operationId?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString()
        val now = nowEpochMs()
        val effectiveUpdatedAt = transaction.updatedAtEpochMs.takeIf { it > 0L } ?: now
        alignLegacyLocalSyncMetadata(transaction, opId, effectiveUpdatedAt)
        val payload = OutboxTransactionPayload(
            operationId = opId,
            remoteId = transaction.remoteId,
            localTransactionId = transaction.id,
            walletRemoteId = walletRemoteId,
            type = transaction.type,
            amountMinor = transaction.amountCents,
            categoryId = transaction.category,
            note = transaction.note,
            occurredAtEpochMs = transaction.occurredAt,
            updatedAtEpochMs = effectiveUpdatedAt,
            deletedAtEpochMs = null,
            createdByName = transaction.createdByName.orEmpty(),
        )
        outboxDao.upsert(
            SyncOutboxEntity(
                operationId = opId,
                entityType = SyncOutboxEntity.ENTITY_TYPE_TRANSACTION,
                entityId = transaction.id.toString(),
                walletRemoteId = walletRemoteId,
                action = SyncOutboxEntity.ACTION_UPSERT,
                payloadJson = json.encodeToString(OutboxTransactionPayload.serializer(), payload),
                status = SyncOutboxEntity.STATUS_PENDING,
                retryCount = 0,
                lastError = null,
                createdAtEpochMs = now,
                updatedAtEpochMs = now,
            ),
        )
        return opId
    }

    private suspend fun alignLegacyLocalSyncMetadata(
        transaction: TransactionEntity,
        effectiveOpId: String,
        effectiveUpdatedAt: Long,
    ) {
        if (transaction.id <= 0L) return
        if (transaction.updatedAtEpochMs > 0L && !transaction.operationId.isNullOrBlank()) return
        val currentLocal = transactionDao.getById(transaction.id) ?: return
        val needsOpId = currentLocal.operationId.isNullOrBlank()
        val needsTimestamp = currentLocal.updatedAtEpochMs <= 0L
        if (!needsOpId && !needsTimestamp) return
        transactionDao.upsert(
            currentLocal.copy(
                operationId = if (needsOpId) effectiveOpId else currentLocal.operationId,
                updatedAtEpochMs = if (needsTimestamp) effectiveUpdatedAt else currentLocal.updatedAtEpochMs,
            ),
        )
    }

    suspend fun enqueueTransactionSoftDelete(
        walletRemoteId: String,
        transaction: TransactionEntity,
        deletedAtEpochMs: Long,
    ): String {
        val opId = transaction.operationId?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString()
        val now = nowEpochMs()
        val effectiveUpdatedAt = maxOf(transaction.updatedAtEpochMs, deletedAtEpochMs)
        val payload = OutboxTransactionPayload(
            operationId = opId,
            remoteId = transaction.remoteId,
            localTransactionId = transaction.id,
            walletRemoteId = walletRemoteId,
            type = transaction.type,
            amountMinor = transaction.amountCents,
            categoryId = transaction.category,
            note = transaction.note,
            occurredAtEpochMs = transaction.occurredAt,
            updatedAtEpochMs = effectiveUpdatedAt,
            deletedAtEpochMs = deletedAtEpochMs,
            createdByName = transaction.createdByName.orEmpty(),
        )
        outboxDao.upsert(
            SyncOutboxEntity(
                operationId = opId,
                entityType = SyncOutboxEntity.ENTITY_TYPE_TRANSACTION,
                entityId = transaction.id.toString(),
                walletRemoteId = walletRemoteId,
                action = SyncOutboxEntity.ACTION_DELETE,
                payloadJson = json.encodeToString(OutboxTransactionPayload.serializer(), payload),
                status = SyncOutboxEntity.STATUS_PENDING,
                retryCount = 0,
                lastError = null,
                createdAtEpochMs = now,
                updatedAtEpochMs = now,
            ),
        )
        return opId
    }

    suspend fun processPending(
        maxRetries: Int = DEFAULT_MAX_RETRIES,
        verifiedWalletIds: Set<String>? = null,
    ): SyncProcessResult = syncMutex.withLock {
        val items = outboxDao.getRetryable(maxRetries)
        if (!remoteGateway.isAvailable) {
            return@withLock SyncProcessResult(skippedCount = items.size)
        }

        var synced = 0
        var failed = 0
        var skipped = 0

        for (item in items) {
            if (item.entityType != SyncOutboxEntity.ENTITY_TYPE_TRANSACTION ||
                (verifiedWalletIds != null && item.walletRemoteId !in verifiedWalletIds)
            ) {
                skipped++
                continue
            }
            val now = nowEpochMs()
            var decodedPayload: OutboxTransactionPayload? = null
            try {
                val payload = json.decodeFromString(OutboxTransactionPayload.serializer(), item.payloadJson)
                if (payload.walletRemoteId != item.walletRemoteId) {
                    skipped++
                } else {
                    decodedPayload = payload
                    val remoteDto = RemoteSharedTransactionDto(
                        operationId = payload.operationId,
                        walletId = payload.walletRemoteId,
                        createdByName = payload.createdByName,
                        type = payload.type,
                        amountMinor = payload.amountMinor,
                        categoryId = payload.categoryId,
                        note = payload.note,
                        occurredAt = Instant.fromEpochMilliseconds(payload.occurredAtEpochMs).toString(),
                        updatedAt = Instant.fromEpochMilliseconds(payload.updatedAtEpochMs).toString(),
                        deletedAt = payload.deletedAtEpochMs?.let { Instant.fromEpochMilliseconds(it).toString() },
                    )
                    val savedRemote = remoteGateway.upsertTransaction(remoteDto)
                    transactionDao.markSyncSynced(
                        id = payload.localTransactionId,
                        operationId = payload.operationId,
                        expectedUpdatedAt = payload.updatedAtEpochMs,
                        expectedDeletedAt = payload.deletedAtEpochMs,
                        remoteId = savedRemote.id,
                        createdByUserId = savedRemote.createdBy,
                        createdByName = savedRemote.createdByName.ifBlank { null },
                        remoteUpdatedAt = parseEpochMsOrZero(savedRemote.updatedAt),
                    )
                    outboxDao.updateStatus(
                        operationId = item.operationId,
                        expectedUpdatedAt = item.updatedAtEpochMs,
                        expectedPayloadJson = item.payloadJson,
                        expectedStatus = item.status,
                        status = SyncOutboxEntity.STATUS_SYNCED,
                        retryCount = item.retryCount,
                        lastError = null,
                        updatedAt = now,
                    )
                    synced++
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val syncError = normalizeSharedWalletSyncError(error)
                // Authentication can recover; do not burn a row's retry budget or alter its payload.
                if (syncError is SharedWalletSessionRequiredException) throw syncError
                failed++
                val markedFailed = outboxDao.updateStatus(
                    operationId = item.operationId,
                    expectedUpdatedAt = item.updatedAtEpochMs,
                    expectedPayloadJson = item.payloadJson,
                    expectedStatus = item.status,
                    status = SyncOutboxEntity.STATUS_FAILED,
                    retryCount = item.retryCount + 1,
                    // Persist only fixed codes, never raw request errors (which can include headers).
                    lastError = if (syncError is SharedWalletPermissionDeniedException) {
                        SyncOutboxEntity.ERROR_PERMISSION_DENIED
                    } else {
                        SyncOutboxEntity.ERROR_PUSH_FAILED
                    },
                    updatedAt = now,
                )
                if (markedFailed > 0) {
                    decodedPayload?.let { payload ->
                        transactionDao.markSyncFailed(
                            payload.localTransactionId,
                            payload.operationId,
                            payload.updatedAtEpochMs,
                        )
                    }
                }
            }
        }

        if (synced > 0) {
            outboxDao.purgeSynced()
        }
        SyncProcessResult(syncedCount = synced, failedCount = failed, skippedCount = skipped)
    }

    suspend fun applyRemoteTransaction(
        remote: RemoteSharedTransactionDto,
        localWalletId: Long,
    ): ConflictResolutionOutcome = syncMutex.withLock {
        runInTransaction {
            requireMatchingRemoteWallet(localWalletId, remote.walletId)
            applyRemoteTransactionInTx(remote, localWalletId)
        }
    }

    internal suspend fun applyRemotePage(rows: List<RemoteSharedTransactionDto>, wallet: Wallet) = syncMutex.withLock {
        runInTransaction {
            val remoteId = requireNotNull(wallet.remoteId)
            requireMatchingRemoteWallet(wallet.id, remoteId, wallet.currencyCode)
            for (row in rows) {
                if (row.walletId != remoteId) throw SharedWalletLedgerConflictException()
                applyRemoteTransactionInTx(row, wallet.id)
            }
        }
    }

    internal suspend fun applyRemoteDelete(remoteTransactionId: String, remoteWalletId: String, localWalletId: Long) =
        syncMutex.withLock {
            runInTransaction {
                requireMatchingRemoteWallet(localWalletId, remoteWalletId)
                val existing = transactionDao.getByRemoteId(remoteTransactionId) ?: return@runInTransaction
                if (existing.walletId != localWalletId) throw SharedWalletLedgerConflictException()
                val queuedStatus = existing.operationId?.let { outboxDao.getByOperationId(it)?.status }
                val hasUnfinishedOperation = queuedStatus == SyncOutboxEntity.STATUS_PENDING ||
                    queuedStatus == SyncOutboxEntity.STATUS_FAILED
                if (existing.syncStatus == SyncStatus.PENDING.name ||
                    existing.syncStatus == SyncStatus.FAILED.name ||
                    hasUnfinishedOperation
                ) {
                    throw SharedWalletLedgerConflictException()
                }
                requireNoFinancialLinks(existing.id)
                val now = nowEpochMs()
                transactionDao.markSoftDeleted(existing.id, now, now, SyncStatus.SYNCED.name)
            }
        }

    private suspend fun requireMatchingRemoteWallet(localId: Long, remoteId: String, expectedCurrency: String? = null) {
        val db = database ?: return
        val wallet = db.walletDao().getById(localId) ?: throw SharedWalletLedgerConflictException()
        val bindingMatches = wallet.isShared && wallet.remoteId == remoteId
        val currencyMatches = expectedCurrency == null || wallet.currencyCode.equals(expectedCurrency, ignoreCase = true)
        if (!bindingMatches || !currencyMatches || wallet.syncStatus == SyncStatus.FAILED.name) {
            throw SharedWalletLedgerConflictException()
        }
    }

    private suspend fun requireNoFinancialLinks(transactionId: Long) {
        val db = database ?: return
        if (db.debtDao().hasPaymentForTransaction(transactionId) ||
            db.billSplitDao().hasReconciliationForTransaction(transactionId)
        ) {
            throw SharedWalletLedgerConflictException()
        }
    }

    private suspend fun applyRemoteTransactionInTx(
        remote: RemoteSharedTransactionDto,
        localWalletId: Long,
    ): ConflictResolutionOutcome {
        val remoteUpdatedMs = parseEpochMsOrZero(remote.updatedAt)
        val remoteOccurredMs = parseEpochMsOrZero(remote.occurredAt).takeIf { it > 0L } ?: nowEpochMs()
        val remoteDeletedMs = remote.deletedAt?.let(::parseEpochMsOrZero)?.takeIf { it > 0L }

        val existing = findMatchingTransaction(remote, localWalletId)

        if (shouldKeepLocalVersion(existing, remote.operationId, remoteUpdatedMs)) {
            return ConflictResolutionOutcome.KEPT_LOCAL_NEWER
        }

        val normalizedType = if (remote.type.equals(TransactionType.INCOME.name, ignoreCase = true)) {
            TransactionType.INCOME.name
        } else {
            TransactionType.EXPENSE.name
        }
        val normalizedCategory = Category.safeValueOf(remote.categoryId).id

        val merged = TransactionEntity(
            id = existing?.id ?: 0L,
            amountCents = remote.amountMinor.coerceAtLeast(1L),
            type = normalizedType,
            category = normalizedCategory,
            note = remote.note.take(MAX_NOTE_LENGTH),
            occurredAt = remoteOccurredMs,
            walletId = localWalletId,
            createdAt = existing?.createdAt ?: remoteOccurredMs,
            isAutoCapture = existing?.isAutoCapture ?: false,
            isInternalTransfer = existing?.isInternalTransfer ?: false,
            transferGroupId = existing?.transferGroupId,
            remoteId = remote.id ?: existing?.remoteId,
            operationId = remote.operationId,
            syncStatus = SyncStatus.SYNCED.name,
            createdByUserId = remote.createdBy ?: existing?.createdByUserId,
            createdByName = remote.createdByName.ifBlank { existing?.createdByName.orEmpty() }
                .ifBlank { null },
            updatedAtEpochMs = maxOf(remoteUpdatedMs, existing?.updatedAtEpochMs ?: 0L),
            deletedAtEpochMs = remoteDeletedMs,
        )
        if (existing != null) {
            val changesAmountOrType = existing.amountCents != remote.amountMinor ||
                !existing.type.equals(remote.type, ignoreCase = true)
            val changesDeletion = existing.deletedAtEpochMs != merged.deletedAtEpochMs ||
                (remote.deletedAt != null && remoteDeletedMs == null)
            val changesDateOrDeletion = existing.occurredAt != merged.occurredAt || changesDeletion
            if (changesAmountOrType || changesDateOrDeletion) requireNoFinancialLinks(existing.id)
        }
        transactionDao.upsert(merged)

        return when {
            remoteDeletedMs != null -> ConflictResolutionOutcome.SOFT_DELETED
            existing == null -> ConflictResolutionOutcome.INSERTED
            else -> ConflictResolutionOutcome.UPDATED_FROM_REMOTE
        }
    }

    private suspend fun findMatchingTransaction(
        remote: RemoteSharedTransactionDto,
        localWalletId: Long,
    ): TransactionEntity? {
        val byRemoteId = remote.id?.let { transactionDao.getByRemoteId(it) }
        val byOperationId = transactionDao.getByOperationId(remote.operationId)
        val matchesDifferentRows = byRemoteId != null && byOperationId != null && byRemoteId.id != byOperationId.id
        val operationRemoteId = byOperationId?.remoteId
        val operationAlreadyBound = operationRemoteId != null && remote.id != null && operationRemoteId != remote.id
        val existing = byRemoteId ?: byOperationId
        if (matchesDifferentRows || operationAlreadyBound || (existing != null && existing.walletId != localWalletId)) {
            throw SharedWalletLedgerConflictException()
        }
        return existing
    }

    private fun shouldKeepLocalVersion(
        existing: TransactionEntity?,
        remoteOperationId: String,
        remoteUpdatedMs: Long,
    ): Boolean {
        if (existing == null) return false
        val hasPendingDifferentOp =
            existing.syncStatus == SyncStatus.PENDING.name && existing.operationId != remoteOperationId
        val localIsNewer = existing.updatedAtEpochMs > remoteUpdatedMs
        return hasPendingDifferentOp || localIsNewer
    }

    private suspend fun <T> runInTransaction(block: suspend () -> T): T =
        if (database != null) {
            database.withTransaction { block() }
        } else {
            block()
        }

    private fun parseEpochMsOrZero(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        return runCatching { Instant.parse(raw.trim()).toEpochMilliseconds() }.getOrDefault(0L)
    }

    companion object {
        const val DEFAULT_MAX_RETRIES = 5
        private const val MAX_NOTE_LENGTH = 200
    }
}
