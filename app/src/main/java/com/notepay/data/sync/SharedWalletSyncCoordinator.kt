package com.notepay.data.sync

import android.content.Context
import androidx.room.withTransaction
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.dao.TransactionDao
import com.notepay.data.mapper.TransactionMapper
import com.notepay.data.remote.supabase.SupabaseClientProvider
import com.notepay.domain.model.SharedWalletRole
import com.notepay.domain.model.SyncStatus
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.ReconciledTransactionException
import com.notepay.domain.model.Wallet
import com.notepay.domain.repository.AuthRepository
import com.notepay.domain.repository.SharedWalletCurrencyConflictException
import com.notepay.domain.repository.SharedWalletLedgerConflictException
import com.notepay.domain.shared.SharedWalletPermissionDeniedException
import com.notepay.domain.shared.SharedWalletPermissionGuard
import com.notepay.domain.shared.SharedTransactionSyncPort
import com.notepay.worker.SharedWalletSyncWorker
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.jan.supabase.auth.auth
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Coordinates permission checks, author metadata enrichment, outbox queueing,
 * and background WorkManager scheduling for transactions written into shared wallets.
 */
@Singleton
class SharedWalletSyncCoordinator @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val outboxProcessor: SyncOutboxProcessor,
    private val transactionDao: TransactionDao,
    private val transactionMapper: TransactionMapper,
    private val authRepository: AuthRepository,
    private val supabaseClientProvider: SupabaseClientProvider,
    private val database: NotePayDatabase,
) : SharedTransactionSyncPort {
    fun currentEffectiveUserId(): String? =
        supabaseClientProvider.client?.auth?.currentUserOrNull()?.id
            ?: authRepository.currentUser?.uid

    override fun prepareTransactionForUpsert(
        wallet: Wallet,
        incoming: Transaction,
        existing: Transaction?,
        nowEpochMs: Long,
    ): Transaction {
        if (!wallet.isShared) return incoming
        if (wallet.syncStatus == SyncStatus.FAILED) throw SharedWalletCurrencyConflictException()

        val userId = currentEffectiveUserId()
        val allowed = if (incoming.id == 0L) {
            SharedWalletPermissionGuard.canAddTransaction(wallet)
        } else {
            SharedWalletPermissionGuard.canEditTransaction(
                wallet = wallet,
                transaction = existing ?: incoming,
                currentUserId = userId,
            )
        }
        if (!allowed) {
            throw SharedWalletPermissionDeniedException(
                "Permission denied: role=${wallet.sharedRole} cannot modify shared wallet ${wallet.id}",
            )
        }

        val displayName = incoming.createdByName
            ?: existing?.createdByName
            ?: authRepository.currentUser?.displayName?.takeIf { it.isNotBlank() }
            ?: authRepository.currentUser?.email?.substringBefore('@')
        val operationId = existing?.operationId
            ?: incoming.operationId
            ?: UUID.randomUUID().toString()

        return incoming.copy(
            remoteId = existing?.remoteId ?: incoming.remoteId,
            operationId = operationId,
            syncStatus = SyncStatus.PENDING,
            createdByUserId = existing?.createdByUserId ?: incoming.createdByUserId ?: userId,
            createdByName = displayName,
            updatedAtEpochMs = maxOf(nowEpochMs, incoming.updatedAtEpochMs, (existing?.updatedAtEpochMs ?: 0L) + 1L),
            deletedAtEpochMs = null,
        )
    }

    override suspend fun saveSharedTransaction(wallet: Wallet, write: suspend () -> Long): Long {
        requireNotNull(wallet.remoteId?.takeIf { it.isNotBlank() })
        val id = database.withTransaction {
            val savedId = write()
            enqueueSharedTransactionInTransaction(wallet, savedId)
            savedId
        }
        scheduleSync()
        return id
    }

    override suspend fun saveSharedTransferPair(
        fromWallet: Wallet,
        toWallet: Wallet,
        writePair: suspend () -> Pair<Long, Long>,
    ): Pair<Long, Long> {
        if (!fromWallet.isShared && !toWallet.isShared) {
            return writePair()
        }
        if (fromWallet.isShared) {
            requireNotNull(fromWallet.remoteId?.takeIf { it.isNotBlank() }) {
                "Shared source wallet ${fromWallet.id} requires a non-blank remoteId"
            }
        }
        if (toWallet.isShared) {
            requireNotNull(toWallet.remoteId?.takeIf { it.isNotBlank() }) {
                "Shared target wallet ${toWallet.id} requires a non-blank remoteId"
            }
        }
        val ids = database.withTransaction {
            val (outgoingId, incomingId) = writePair()
            if (fromWallet.isShared) {
                enqueueSharedTransactionInTransaction(fromWallet, outgoingId)
            }
            if (toWallet.isShared) {
                enqueueSharedTransactionInTransaction(toWallet, incomingId)
            }
            outgoingId to incomingId
        }
        scheduleSync()
        return ids
    }

    override suspend fun enqueueSharedTransactionInTransaction(
        wallet: Wallet,
        transactionId: Long,
    ) {
        if (!wallet.isShared) return
        val current = requireWritableSharedWallet(wallet)
        val entity = checkNotNull(transactionDao.getById(transactionId)) {
            "Transaction $transactionId not found for shared sync enqueue"
        }
        val allowed = SharedWalletPermissionGuard.canEditTransaction(
            current, transactionMapper.toDomain(entity), currentEffectiveUserId(),
        )
        if (entity.walletId != current.id || !allowed) throw SharedWalletPermissionDeniedException()
        outboxProcessor.enqueueTransactionUpsert(requireNotNull(current.remoteId), entity)
    }

    private suspend fun loadBoundSharedWallet(wallet: Wallet): Wallet? {
        val stored = database.walletDao().getById(wallet.id) ?: return null
        val remoteId = stored.remoteId?.takeIf { it.isNotBlank() } ?: return null
        if (!stored.isShared || remoteId != wallet.remoteId) return null
        return wallet.copy(
            currencyCode = stored.currencyCode,
            sharedRole = SharedWalletRole.fromString(stored.sharedRole),
            syncStatus = SyncStatus.fromString(stored.syncStatus),
        )
    }

    private suspend fun requireWritableSharedWallet(wallet: Wallet): Wallet {
        val current = loadBoundSharedWallet(wallet) ?: throw SharedWalletPermissionDeniedException()
        if (current.syncStatus == SyncStatus.FAILED || !current.currencyCode.equals(wallet.currencyCode, ignoreCase = true)) {
            throw SharedWalletCurrencyConflictException()
        }
        return current
    }

    override fun scheduleSync() {
        SharedWalletSyncWorker.enqueueOneTime(context)
    }

    override suspend fun retryTransactionSync(wallet: Wallet, transactionId: Long): Boolean {
        if (!wallet.isShared) return false
        val scheduled = database.withTransaction {
            val current = loadBoundSharedWallet(wallet) ?: return@withTransaction false
            if (current.syncStatus == SyncStatus.FAILED || !current.currencyCode.equals(wallet.currencyCode, ignoreCase = true)) {
                return@withTransaction false
            }
            val entity = transactionDao.getById(transactionId) ?: return@withTransaction false
            if (
                entity.walletId != wallet.id || entity.deletedAtEpochMs != null ||
                entity.syncStatus != SyncStatus.FAILED.name
            ) {
                return@withTransaction false
            }
            val currentActor = currentEffectiveUserId() ?: return@withTransaction false
            if (!SharedWalletPermissionGuard.canEditTransaction(current, transactionMapper.toDomain(entity), currentActor)) {
                return@withTransaction false
            }
            val queued = entity.operationId?.let { database.syncOutboxDao().getByOperationId(it) }
            if (queued != null && (queued.walletRemoteId != current.remoteId || queued.entityId != entity.id.toString())) {
                return@withTransaction false
            }
            val effectiveOpId = entity.operationId?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
            val effectiveUpdatedAt = entity.updatedAtEpochMs.takeIf { it > 0L } ?: outboxProcessor.currentEpochMs()
            val updatedEntity = entity.copy(
                operationId = effectiveOpId,
                updatedAtEpochMs = effectiveUpdatedAt,
                syncStatus = SyncStatus.PENDING.name,
            )
            outboxProcessor.enqueueTransactionUpsert(requireNotNull(current.remoteId), updatedEntity)
            transactionDao.upsert(updatedEntity)
            true
        }
        if (scheduled) SharedWalletSyncWorker.enqueueOneTime(context)
        return scheduled
    }

    override suspend fun deleteSharedTransactionInTransaction(
        wallet: Wallet,
        txId: Long,
        nowEpochMs: Long,
    ): Boolean {
        if (!wallet.isShared) return false
        val current = requireWritableSharedWallet(wallet)
        val entity = transactionDao.getById(txId) ?: return true
        val domainTx = transactionMapper.toDomain(entity)
        val userId = currentEffectiveUserId()
        if (entity.walletId != current.id || !SharedWalletPermissionGuard.canDeleteTransaction(current, domainTx, userId)) {
            throw SharedWalletPermissionDeniedException(
                "Permission denied: role=${current.sharedRole} cannot delete transaction $txId",
            )
        }
        if (database.billSplitDao().hasReconciliationForTransaction(txId)) {
            throw ReconciledTransactionException()
        }
        val nextUpdatedAt = maxOf(nowEpochMs, entity.updatedAtEpochMs + 1L)
        val effectiveOpId = entity.operationId?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val updatedEntity = entity.copy(
            operationId = effectiveOpId,
            deletedAtEpochMs = nowEpochMs,
            updatedAtEpochMs = nextUpdatedAt,
            syncStatus = SyncStatus.PENDING.name,
        )
        transactionDao.upsert(updatedEntity)
        outboxProcessor.enqueueTransactionSoftDelete(requireNotNull(current.remoteId), updatedEntity, nowEpochMs)
        return true
    }

    override suspend fun deleteSharedTransaction(
        wallet: Wallet,
        txId: Long,
        nowEpochMs: Long,
    ): Boolean {
        if (!wallet.isShared) return false
        val shouldSync = database.withTransaction {
            if (database.debtDao().hasPaymentForTransaction(txId)) throw SharedWalletLedgerConflictException()
            deleteSharedTransactionInTransaction(wallet, txId, nowEpochMs) &&
                !wallet.remoteId.isNullOrBlank()
        }
        if (shouldSync) {
            scheduleSync()
        }
        return true
    }
}
