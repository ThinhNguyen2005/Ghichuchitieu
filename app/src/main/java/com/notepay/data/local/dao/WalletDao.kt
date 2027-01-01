package com.notepay.data.local.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import com.notepay.data.local.entity.WalletEntity
import com.notepay.domain.model.SyncStatus
import com.notepay.domain.repository.WalletReferencedByDebtException
import kotlinx.coroutines.flow.Flow

@Dao
interface WalletDao {
    @Query("SELECT * FROM wallets")
    suspend fun getAll(): List<WalletEntity>

    @Query("DELETE FROM wallets")
    suspend fun deleteAll()

    @Query("SELECT * FROM wallets ORDER BY created_at ASC")
    fun observeAll(): Flow<List<WalletEntity>>

    @Query("SELECT * FROM wallets WHERE is_archived = 0 ORDER BY created_at ASC")
    fun observeNonArchived(): Flow<List<WalletEntity>>

    @Query("SELECT * FROM wallets WHERE is_active = 1 LIMIT 1")
    fun observeActive(): Flow<WalletEntity?>

    @Query("SELECT * FROM wallets WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): WalletEntity?

    @Query("SELECT * FROM wallets WHERE remote_id = :remoteId LIMIT 1")
    suspend fun getByRemoteId(remoteId: String): WalletEntity?

    @Query("SELECT * FROM wallets WHERE is_shared = 1 ORDER BY created_at ASC")
    suspend fun getSharedWallets(): List<WalletEntity>

    @Query("SELECT * FROM wallets WHERE is_shared = 1 ORDER BY created_at ASC")
    fun observeSharedWallets(): Flow<List<WalletEntity>>

    @Query(
        "SELECT EXISTS(SELECT 1 FROM debts WHERE wallet_id = :id) " +
            "OR EXISTS(SELECT 1 FROM debt_payments WHERE wallet_id = :id)",
    )
    suspend fun hasDebtReferences(id: Long): Boolean

    // Both local edits and shared wallet metadata updates must preserve the debt currency.
    @Transaction
    suspend fun upsert(entity: WalletEntity): Long {
        val current = if (entity.id == 0L) null else getById(entity.id)
        if (current != null && !current.currencyCode.equals(entity.currencyCode, ignoreCase = true)) {
            val syncPaused = current.isShared && current.syncStatus == SyncStatus.FAILED.name
            if (syncPaused || hasDebtReferences(entity.id)) throw WalletReferencedByDebtException()
        }
        return upsertRow(entity)
    }

    @Upsert
    suspend fun upsertRow(entity: WalletEntity): Long

    @Query("UPDATE wallets SET is_shared = 1, sync_status = 'FAILED', shared_role = :role WHERE id = :id")
    suspend fun markSharedCurrencyConflict(id: Long, role: String)

    @Query("UPDATE wallets SET initial_balance_cents = :initialBalanceCents WHERE id = :walletId")
    suspend fun updateInitialBalance(walletId: Long, initialBalanceCents: Long): Int

    @Query("DELETE FROM wallets WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("UPDATE wallets SET is_archived = :isArchived WHERE id = :id")
    suspend fun setArchived(id: Long, isArchived: Boolean)

    @Query("UPDATE wallets SET is_active = 0")
    suspend fun clearActive()

    @Query("UPDATE wallets SET is_active = 1 WHERE id = :id")
    suspend fun setActive(id: Long)

    @Transaction
    suspend fun setActiveExclusive(id: Long) {
        clearActive()
        setActive(id)
    }
}
