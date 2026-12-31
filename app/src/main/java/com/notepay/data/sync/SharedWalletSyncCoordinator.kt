package com.notepay.data.sync

import android.content.Context
import com.notepay.data.local.LedgerAuthority
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.mapper.TransactionMapper
import com.notepay.domain.model.SyncStatus
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.ReconciledTransactionException
import com.notepay.domain.model.Wallet
import com.notepay.domain.shared.SharedWalletPermissionDeniedException
import com.notepay.domain.shared.SharedWalletPermissionGuard
import com.notepay.domain.shared.SharedTransactionSyncPort
import com.notepay.worker.SharedWalletSyncWorker
import dagger.hilt.android.qualifiers.ApplicationContext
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
    private val authority: LedgerAuthority,
    private val queue: OwnedOutboxQueue,
    private val transactionMapper: TransactionMapper,
    private val database: NotePayDatabase,
) : SharedTransactionSyncPort {
    fun currentEffectiveUserId(): String? =
        authority.permit.value?.actor?.subject?.toString()

    override fun prepareTransactionForUpsert(
        wallet: Wallet,
        incoming: Transaction,
        existing: Transaction?,
        nowEpochMs: Long,
    ): Transaction {
        if (!wallet.isShared) return incoming

        val permit = requirePermit()
        val userId = checkNotNull(permit.actor).subject.toString()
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

        // Only a previously stored immutable author label may survive an edit. New shared
        // transactions use a blank optional label, not mutable Firebase profile metadata.
        val displayName = existing?.createdByName
        val operationId = existing?.operationId
            ?: incoming.operationId
            ?: UUID.randomUUID().toString()

        authority.requireCurrent(permit)
        return incoming.copy(
            remoteId = existing?.remoteId ?: incoming.remoteId,
            operationId = operationId,
            syncStatus = SyncStatus.PENDING,
            createdByUserId = if (existing == null) userId else existing.createdByUserId,
            createdByName = displayName,
            updatedAtEpochMs = maxOf(nowEpochMs, incoming.updatedAtEpochMs, (existing?.updatedAtEpochMs ?: 0L) + 1L),
            deletedAtEpochMs = null,
        )
    }

    private fun requirePermit(): LedgerAuthority.Permit =
        checkNotNull(authority.permit.value?.takeIf { it.actor != null }) { "Verified shared actor required" }

    override suspend fun saveSharedTransaction(wallet: Wallet, write: suspend () -> Long): Long {
        val permit = requirePermit()
        val id = authority.transact(permit) {
            val saved = write()
            enqueueSharedTransactionInTransaction(wallet, saved)
            saved
        }
        scheduleSync()
        return id
    }

    override suspend fun saveSharedTransferPair(
        fromWallet: Wallet, toWallet: Wallet, writePair: suspend () -> Pair<Long, Long>,
    ): Pair<Long, Long> {
        val fromLocal = !fromWallet.isShared && fromWallet.remoteId == null
        val toLocal = !toWallet.isShared && toWallet.remoteId == null
        if (fromLocal && toLocal) return writePair()
        // Server has no atomic pair RPC or persisted transfer group. Reject before callback/outbox.
        throw com.notepay.domain.model.SharedTransferUnsupportedException()
    }

    override suspend fun enqueueSharedTransactionInTransaction(wallet: Wallet, transactionId: Long) {
        if (!wallet.isShared) return
        val permit = authority.transactionPermit()
        val actor = checkNotNull(permit.actor)
        val dao = database.scopedLedgerDao()
        val currentWallet = checkNotNull(dao.getWallet(actor.scopeKey, wallet.id))
        require(currentWallet.scopeKey == actor.scopeKey && currentWallet.remoteId == wallet.remoteId)
        val row = checkNotNull(dao.getOwnedTransaction(actor.scopeKey, transactionId, wallet.id))
        queue.enqueue(row)
    }

    override fun scheduleSync() {
        SharedWalletSyncWorker.enqueueOneTime(context)
    }

    override suspend fun retryTransactionSync(wallet: Wallet, transactionId: Long): Boolean {
        if (!wallet.isShared) return false
        val permit = requirePermit()
        val queued = authority.transact(permit) {
            val actor = checkNotNull(permit.actor)
            val dao = database.scopedLedgerDao()
            val entity = dao.getOwnedTransaction(actor.scopeKey, transactionId, wallet.id) ?: return@transact false
            if (entity.deletedAtEpochMs != null || entity.syncStatus != SyncStatus.FAILED.name) return@transact false
            val updated = entity.copy(
                operationId = entity.operationId?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString(),
                updatedAtEpochMs = maxOf(entity.updatedAtEpochMs, System.currentTimeMillis()),
                syncStatus = SyncStatus.PENDING.name,
            )
            check(dao.updateTransaction(updated) == 1)
            queue.enqueue(updated)
            true
        }
        if (queued) scheduleSync()
        return queued
    }

    override suspend fun deleteSharedTransactionInTransaction(wallet: Wallet, txId: Long, nowEpochMs: Long): Boolean {
        if (!wallet.isShared) return false
        val permit = authority.transactionPermit()
        val actor = checkNotNull(permit.actor)
        val dao = database.scopedLedgerDao()
        val stored = checkNotNull(dao.getWallet(actor.scopeKey, wallet.id))
        require(stored.scopeKey == actor.scopeKey && stored.remoteId == wallet.remoteId)
        val entity = checkNotNull(dao.getOwnedTransaction(actor.scopeKey, txId, wallet.id))
        val authorizedWallet = wallet.copy(sharedRole = checkNotNull(com.notepay.domain.model.SharedWalletRole.fromString(stored.sharedRole)))
        if (!SharedWalletPermissionGuard.canDeleteTransaction(
                authorizedWallet, transactionMapper.toDomain(entity), actor.subject.toString(),
            )
        ) throw SharedWalletPermissionDeniedException("Shared wallet permission denied")
        if (database.billSplitDao().hasReconciliationForTransaction(txId) || dao.hasDebtPaymentLink(txId))
            throw ReconciledTransactionException()
        require(!entity.isInternalTransfer && entity.transferGroupId == null) { "Transfer must be deleted as a pair" }
        val updated = entity.copy(
            operationId = entity.operationId?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString(),
            deletedAtEpochMs = nowEpochMs,
            updatedAtEpochMs = maxOf(nowEpochMs, entity.updatedAtEpochMs + 1),
            syncStatus = SyncStatus.PENDING.name,
        )
        check(dao.updateTransaction(updated) == 1)
        queue.enqueue(updated)
        return true
    }

    override suspend fun deleteSharedTransaction(wallet: Wallet, txId: Long, nowEpochMs: Long): Boolean {
        if (!wallet.isShared) return false
        val deleted = authority.transact(requirePermit()) { deleteSharedTransactionInTransaction(wallet, txId, nowEpochMs) }
        if (deleted) scheduleSync()
        return deleted
    }
}
