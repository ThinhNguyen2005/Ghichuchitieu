package com.notepay.data.sync

import android.content.Context
import androidx.room.withTransaction
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.dao.TransactionDao
import com.notepay.data.mapper.TransactionMapper
import com.notepay.data.remote.supabase.SupabaseClientProvider
import com.notepay.domain.model.SyncStatus
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.Wallet
import com.notepay.domain.repository.AuthRepository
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
        val remoteWalletId = requireNotNull(wallet.remoteId?.takeIf { it.isNotBlank() })
        val id = database.withTransaction {
            val savedId = write()
            val entity = checkNotNull(transactionDao.getById(savedId))
            outboxProcessor.enqueueTransactionUpsert(remoteWalletId, entity)
            savedId
        }
        SharedWalletSyncWorker.enqueueOneTime(context)
        return id
    }

    override suspend fun retryTransactionSync(wallet: Wallet, transactionId: Long): Boolean {
        val remoteWalletId = requireNotNull(wallet.remoteId?.takeIf { wallet.isShared && it.isNotBlank() })
        val scheduled = database.withTransaction {
            val entity = transactionDao.getById(transactionId) ?: return@withTransaction false
            if (
                entity.walletId != wallet.id || entity.deletedAtEpochMs != null ||
                entity.syncStatus != SyncStatus.FAILED.name
            ) {
                return@withTransaction false
            }
            outboxProcessor.enqueueTransactionUpsert(remoteWalletId, entity)
            transactionDao.upsert(entity.copy(syncStatus = SyncStatus.PENDING.name))
            true
        }
        if (scheduled) SharedWalletSyncWorker.enqueueOneTime(context)
        return scheduled
    }

    override suspend fun deleteSharedTransaction(
        wallet: Wallet,
        txId: Long,
        nowEpochMs: Long,
    ): Boolean {
        if (!wallet.isShared) return false
        val entity = transactionDao.getById(txId) ?: return true
        val domainTx = transactionMapper.toDomain(entity)
        val userId = currentEffectiveUserId()
        if (!SharedWalletPermissionGuard.canDeleteTransaction(wallet, domainTx, userId)) {
            throw SharedWalletPermissionDeniedException(
                "Permission denied: role=${wallet.sharedRole} cannot delete transaction $txId",
            )
        }
        transactionDao.markSoftDeleted(
            id = txId,
            deletedAtEpochMs = nowEpochMs,
            updatedAtEpochMs = nowEpochMs,
            syncStatus = SyncStatus.PENDING.name,
        )
        val updatedEntity = transactionDao.getById(txId)
        val remoteWalletId = wallet.remoteId?.takeIf { it.isNotBlank() }
        if (updatedEntity != null && remoteWalletId != null) {
            outboxProcessor.enqueueTransactionSoftDelete(remoteWalletId, updatedEntity, nowEpochMs)
            SharedWalletSyncWorker.enqueueOneTime(context)
        }
        return true
    }
}
