package com.notepay.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.notepay.data.local.entity.BillSplitEntity
import com.notepay.data.local.entity.BillSplitCreateReceiptEntity
import com.notepay.data.local.entity.DebtEntity
import com.notepay.data.local.entity.DebtPaymentEntity
import com.notepay.data.local.entity.SyncOutboxEntity
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import com.notepay.data.local.model.WalletBalanceEntry
import com.notepay.data.local.model.WalletStatsProjection
import com.notepay.domain.model.DebtRecoveryRecord
import com.notepay.domain.model.LocalDebtReviewMetadata
import kotlinx.coroutines.flow.Flow

/**
 * Staged scope-aware queries. Caller must hold the current LedgerAuthority permit.
 * Raw legacy DAO paths must be removed or made inaccessible before registration.
 */
@Dao
interface ScopedLedgerDao :
    ScopedQuarantineQueries,
    ScopedWalletQueries,
    ScopedTransactionQueries,
    ScopedDebtQueries,
    ScopedBillSplitQueries,
    ScopedSyncQueries

interface ScopedQuarantineQueries {
    @Query(
        """SELECT (SELECT COUNT(*) FROM wallets WHERE scope_key='QUARANTINE') AS wallets,
            (SELECT COUNT(*) FROM transactions WHERE scope_key='QUARANTINE') AS transactions,
            (SELECT COUNT(*) FROM bill_splits WHERE scope_key='QUARANTINE') AS splits,
            (SELECT COUNT(*) FROM debts WHERE scope_key='QUARANTINE') AS debts,
            (SELECT COUNT(*) FROM debt_payments WHERE scope_key='QUARANTINE') AS payments,
            (SELECT COUNT(*) FROM sync_outbox WHERE scope_key='QUARANTINE') AS queuedChanges""",
    )
    fun observeQuarantine(): Flow<QuarantineSummary>

}

interface ScopedWalletQueries {
    @Query("SELECT w.* FROM wallets w WHERE " + LedgerVisibleSql.WALLET + " ORDER BY w.created_at,w.id")
    fun observeWallets(accountScope: String?): Flow<List<WalletEntity>>

    @Query("SELECT w.* FROM wallets w WHERE w.id=:id AND " + LedgerVisibleSql.WALLET)
    suspend fun getWallet(accountScope: String?, id: Long): WalletEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertWallet(entity: WalletEntity): Long

    @Update(onConflict = OnConflictStrategy.ABORT)
    suspend fun updateWallet(entity: WalletEntity): Int

    @Query(
        """DELETE FROM wallets WHERE id=:id AND scope_key='LOCAL'
           AND NOT EXISTS (SELECT 1 FROM transactions t WHERE t.wallet_id=:id)
           AND NOT EXISTS (SELECT 1 FROM debts d WHERE d.wallet_id=:id)
           AND NOT EXISTS (SELECT 1 FROM debt_payments p WHERE p.wallet_id=:id)""",
    )
    suspend fun deleteEmptyLocalWallet(id: Long): Int

    @Query("UPDATE wallets SET is_active=0 WHERE scope_key='LOCAL'")
    suspend fun clearLocalActive()

    @Query("UPDATE wallets SET is_active=1 WHERE id=:id AND scope_key='LOCAL' AND is_archived=0")
    suspend fun setLocalActive(id: Long): Int

    @Query("UPDATE wallets SET is_archived=:archived WHERE id=:id AND scope_key='LOCAL'")
    suspend fun setLocalArchived(id: Long, archived: Boolean): Int

    @Query("UPDATE wallets SET is_active=0 WHERE scope_key=:scope")
    suspend fun clearOwnedActive(scope: String)

    @Query("UPDATE wallets SET is_active=1 WHERE id=:id AND scope_key=:scope AND is_archived=0")
    suspend fun setOwnedActive(id: Long, scope: String): Int

    @Query("UPDATE wallets SET is_archived=:archived WHERE id=:id AND scope_key=:scope")
    suspend fun setOwnedArchived(id: Long, scope: String, archived: Boolean): Int

    @Query("SELECT w.* FROM wallets w WHERE " + LedgerVisibleSql.WALLET + " ORDER BY w.created_at,w.id")
    suspend fun getWallets(accountScope: String?): List<WalletEntity>

    // Only the selected personal wallet's initial balance changes; metadata and rows remain untouched.
    @Query("UPDATE wallets SET initial_balance_cents=:initialBalance WHERE id=:walletId AND scope_key='LOCAL' AND is_shared=0 AND remote_id IS NULL")
    suspend fun updateLocalInitialBalance(walletId: Long, initialBalance: Long): Int

    @Query("SELECT * FROM wallets WHERE scope_key=:scope AND remote_id=:remoteId")
    suspend fun getOwnedWalletCandidates(scope: String, remoteId: String): List<WalletEntity>

}

interface ScopedTransactionQueries {
    @Query("SELECT t.amount_cents AS amountCents,t.type FROM transactions t WHERE t.wallet_id=:walletId AND t.scope_key='LOCAL' AND t.deleted_at_epoch_ms IS NULL")
    suspend fun getLocalBalanceEntries(walletId: Long): List<WalletBalanceEntry>

    // Corrupt/legacy foreign rows must not be silently interpreted as zero.
    @Query("SELECT EXISTS(SELECT 1 FROM transactions WHERE wallet_id=:walletId AND scope_key!='LOCAL')")
    suspend fun hasUnownedBalanceEntries(walletId: Long): Boolean

    @Query("SELECT t.*" + LedgerVisibleSql.TRANSACTIONS +
        " AND t.occurred_at BETWEEN :startMillis AND :endMillis ORDER BY t.occurred_at DESC,t.id DESC")
    suspend fun getTransactionsInRange(accountScope: String?, startMillis: Long, endMillis: Long): List<TransactionEntity>

    @Query("SELECT t.occurred_at" + LedgerVisibleSql.TRANSACTIONS + " ORDER BY t.occurred_at DESC")
    suspend fun getDates(accountScope: String?): List<Long>

    @Query("SELECT t.*" + LedgerVisibleSql.TRANSACTIONS + " ORDER BY t.occurred_at DESC,t.id DESC")
    fun observeTransactions(accountScope: String?): Flow<List<TransactionEntity>>

    @Query(
        "SELECT t.*" + LedgerVisibleSql.TRANSACTIONS +
            " AND t.occurred_at BETWEEN :startMillis AND :endMillis ORDER BY t.occurred_at DESC,t.id DESC",
    )
    fun observeByRange(accountScope: String?, startMillis: Long, endMillis: Long): Flow<List<TransactionEntity>>

    @Query(
        "SELECT t.*" + LedgerVisibleSql.TRANSACTIONS +
            " AND t.wallet_id=:walletId AND t.occurred_at BETWEEN :startMillis AND :endMillis " +
            "ORDER BY t.occurred_at DESC,t.id DESC",
    )
    fun observeByWalletAndRange(accountScope: String?, walletId: Long, startMillis: Long, endMillis: Long):
        Flow<List<TransactionEntity>>

    @Query("SELECT t.occurred_at" + LedgerVisibleSql.TRANSACTIONS + " ORDER BY t.occurred_at DESC")
    fun observeDates(accountScope: String?): Flow<List<Long>>

    @Query(
        "SELECT t.*" + LedgerVisibleSql.TRANSACTIONS +
            " AND t.is_internal_transfer=0 AND t.occurred_at>=:sinceMillis ORDER BY t.occurred_at,t.id",
    )
    fun observeRecentNonTransfers(accountScope: String?, sinceMillis: Long): Flow<List<TransactionEntity>>

    @Query(
        "SELECT t.*" + LedgerVisibleSql.TRANSACTIONS +
            " AND t.scope_key='LOCAL' AND t.note LIKE '%'||:keyword||'%' " +
            "AND t.occurred_at BETWEEN :startMillis AND :endMillis ORDER BY t.occurred_at DESC,t.id DESC LIMIT 5",
    )
    suspend fun findLocalSimilar(accountScope: String?, keyword: String, startMillis: Long, endMillis: Long):
        List<TransactionEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertTransaction(entity: TransactionEntity): Long

    @Update(onConflict = OnConflictStrategy.ABORT)
    suspend fun updateTransaction(entity: TransactionEntity): Int

    @Query(
        """DELETE FROM transactions WHERE id=:id AND scope_key='LOCAL'
           AND NOT EXISTS (SELECT 1 FROM bill_splits s WHERE
              (s.transaction_id=:id AND s.scope_key!='LOCAL') OR s.reconciliation_tx_id=:id)
           AND NOT EXISTS (SELECT 1 FROM debt_payments p WHERE p.transaction_id=:id)
           AND NOT EXISTS (SELECT 1 FROM sync_outbox o WHERE o.entity_id=CAST(:id AS TEXT)
               OR o.operation_id=transactions.operation_id)""",
    )
    suspend fun deleteLocalTransaction(id: Long): Int

    @Query("SELECT t.*" + LedgerVisibleSql.TRANSACTIONS + " AND t.id=:id")
    fun observeTransaction(accountScope: String?, id: Long): Flow<TransactionEntity?>

    @Query("SELECT t.*" + LedgerVisibleSql.TRANSACTIONS + " AND t.id=:id")
    suspend fun getTransaction(accountScope: String?, id: Long): TransactionEntity?

    @Query(
        "SELECT t.*" + LedgerVisibleSql.TRANSACTIONS +
            " AND t.wallet_id=:walletId ORDER BY t.occurred_at DESC,t.id DESC",
    )
    fun observeByWallet(accountScope: String?, walletId: Long): Flow<List<TransactionEntity>>

    @Query(
        """SELECT t.wallet_id AS walletId,
           COALESCE(SUM(CASE WHEN t.type='INCOME' THEN t.amount_cents ELSE 0 END),0) AS allTimeIncomeCents,
           COALESCE(SUM(CASE WHEN t.type='EXPENSE' THEN t.amount_cents ELSE 0 END),0) AS allTimeExpenseCents,
           COALESCE(SUM(CASE WHEN t.type='INCOME' AND t.is_internal_transfer=0 AND
               t.occurred_at BETWEEN :monthStartMillis AND :monthEndMillis
               THEN t.amount_cents ELSE 0 END),0) AS monthIncomeCents,
           COALESCE(SUM(CASE WHEN t.type='EXPENSE' AND t.is_internal_transfer=0 AND
               t.occurred_at BETWEEN :monthStartMillis AND :monthEndMillis
               THEN t.amount_cents ELSE 0 END),0) AS monthExpenseCents,
           COUNT(*) AS txCount""" + LedgerVisibleSql.TRANSACTIONS + " GROUP BY t.wallet_id",
    )
    fun observeStats(
        accountScope: String?,
        monthStartMillis: Long,
        monthEndMillis: Long,
    ): Flow<List<WalletStatsProjection>>

    @Query("SELECT * FROM transactions WHERE scope_key=:scope AND remote_id=:remoteId")
    suspend fun getOwnedRemoteTransaction(scope: String, remoteId: String): TransactionEntity?

    @Query("SELECT * FROM transactions WHERE scope_key=:scope AND operation_id=:op")
    suspend fun getOwnedOperation(scope: String, op: String): TransactionEntity?

    @Query("SELECT * FROM transactions WHERE scope_key=:scope AND transfer_group_id=:groupId")
    suspend fun getOwnedTransfer(scope: String, groupId: String): List<TransactionEntity>

}

interface ScopedDebtQueries {
    @Query("SELECT d.* FROM debts d WHERE " + LedgerVisibleSql.LOCAL_DEBT + " ORDER BY d.is_settled,d.created_at DESC")
    fun observeDebts(): Flow<List<DebtEntity>>

    @Query("SELECT p.* FROM debt_payments p WHERE " + LedgerVisibleSql.LOCAL_PAYMENT + " ORDER BY p.paid_at DESC")
    fun observePayments(): Flow<List<DebtPaymentEntity>>

    @Query("SELECT d.* FROM debts d WHERE " + LedgerVisibleSql.LOCAL_DEBT + " ORDER BY d.is_settled,d.created_at DESC")
    suspend fun getDebts(): List<DebtEntity>

    @Query("SELECT d.* FROM debts d WHERE d.id=:id AND " + LedgerVisibleSql.LOCAL_DEBT)
    suspend fun getDebt(id: Long): DebtEntity?

    @Query("SELECT p.* FROM debt_payments p WHERE " + LedgerVisibleSql.LOCAL_PAYMENT + " AND p.debt_id=:id ORDER BY p.paid_at DESC")
    suspend fun getDebtPayments(id: Long): List<DebtPaymentEntity>

    @Query("SELECT p.* FROM debt_payments p WHERE p.id=:id AND " + LedgerVisibleSql.LOCAL_PAYMENT)
    suspend fun getDebtPayment(id: Long): DebtPaymentEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertDebt(entity: DebtEntity): Long

    @Update(onConflict = OnConflictStrategy.ABORT)
    suspend fun updateDebt(entity: DebtEntity): Int

    // Global booleans protect relational identity, not an unscoped data read.
    @Query("SELECT EXISTS(SELECT 1 FROM debt_payments WHERE transaction_id=:id)")
    suspend fun hasDebtPaymentLink(id: Long): Boolean

    @Query("SELECT COUNT(*) FROM debt_payments WHERE transaction_id=:id")
    suspend fun countDebtPaymentLinks(id: Long): Int

    @Query("SELECT EXISTS(SELECT 1 FROM bill_splits WHERE transaction_id=:id OR reconciliation_tx_id=:id)")
    suspend fun hasAnyBillSplitLink(id: Long): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM debts WHERE wallet_id=:id) OR EXISTS(SELECT 1 FROM debt_payments WHERE wallet_id=:id)")
    suspend fun hasDebtWalletLink(id: Long): Boolean

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertDebtPayment(entity: DebtPaymentEntity): Long

    @Query("DELETE FROM debts WHERE id=:id AND scope_key=:scope AND NOT EXISTS (SELECT 1 FROM debt_payments p WHERE p.debt_id=:id)")
    suspend fun deleteEmptyDebt(id: Long, scope: String): Int

    @Query("DELETE FROM debt_payments WHERE id=:id AND scope_key=:scope")
    suspend fun deleteDebtPayment(id: Long, scope: String): Int

    @Query(LedgerVisibleSql.DEBT_RECOVERY_PROJECTION)
    fun observeDebtRecovery(accountScope: String?): Flow<List<DebtRecoveryRecord>>

    @Query(LedgerVisibleSql.LOCAL_DEBT_REVIEW_METADATA)
    suspend fun getLocalDebtReviewMetadata(): LocalDebtReviewMetadata

    @Query(LedgerVisibleSql.LOCAL_DEBT_REVIEW_METADATA)
    fun observeLocalDebtReviewMetadata(): Flow<LocalDebtReviewMetadata>

    @Query("SELECT EXISTS(SELECT 1 FROM debts d JOIN debt_payments p ON p.debt_id=d.id AND p.scope_key=d.scope_key JOIN bill_splits s ON s.transaction_id=p.transaction_id OR s.reconciliation_tx_id=p.transaction_id WHERE d.scope_key='LOCAL' AND d.id=:id AND s.reconciliation_tx_id IS NOT NULL)")
    suspend fun hasLocalReconciledDebt(id: Long): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM debt_payments p JOIN debts d ON d.id=p.debt_id AND d.scope_key=p.scope_key JOIN bill_splits s ON s.transaction_id=p.transaction_id OR s.reconciliation_tx_id=p.transaction_id WHERE p.scope_key='LOCAL' AND p.id=:id AND s.reconciliation_tx_id IS NOT NULL)")
    suspend fun hasLocalReconciledPayment(id: Long): Boolean

}

interface ScopedBillSplitQueries {
    @Query("SELECT s.* " + LedgerVisibleSql.LOCAL_SPLIT + " AND s.id=:id")
    suspend fun getLocalSplit(id: Long): BillSplitEntity?

    @Query("SELECT s.* " + LedgerVisibleSql.LOCAL_SPLIT + " AND s.memo_code=:memo")
    suspend fun getLocalSplitByMemo(memo: String): List<BillSplitEntity>

    @Query(
        """SELECT r.* FROM bill_split_create_receipts r
            JOIN transactions t ON t.id=r.transaction_id JOIN wallets w
            ON w.id=t.wallet_id AND w.scope_key=t.scope_key
            WHERE r.request_id=:request AND t.deleted_at_epoch_ms IS NULL AND """ + LedgerVisibleSql.LOCAL_WALLET,
    )
    suspend fun getLocalSplitReceipt(request: String): BillSplitCreateReceiptEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertSplitReceipt(receipt: BillSplitCreateReceiptEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertSplit(entity: BillSplitEntity): Long

    @Update(onConflict = OnConflictStrategy.ABORT)
    suspend fun updateSplit(entity: BillSplitEntity): Int

    @Query("DELETE FROM bill_splits WHERE id=:id AND scope_key='LOCAL' AND reconciliation_tx_id IS NULL")
    suspend fun deleteLocalSplit(id: Long): Int

    @Query("UPDATE bill_splits SET is_paid=1,paid_at=:paidAt WHERE id=:id AND scope_key='LOCAL' AND is_paid=0")
    suspend fun markLocalSplitPaid(id: Long, paidAt: Long): Int

    @Query("UPDATE bill_splits SET is_paid=1,paid_at=:paidAt,reconciliation_tx_id=:incomeId WHERE id=:id AND scope_key='LOCAL' AND is_paid=0")
    suspend fun markLocalSplitReconciled(id: Long, paidAt: Long, incomeId: Long): Int

    @Query("SELECT s.* " + LedgerVisibleSql.LOCAL_SPLIT + " ORDER BY s.created_at DESC")
    fun observeLocalSplits(): Flow<List<BillSplitEntity>>

}

interface ScopedSyncQueries {
    @Query(
        """SELECT o.* FROM sync_outbox o JOIN wallets w ON w.scope_key=o.scope_key AND w.remote_id=o.wallet_remote_id
           JOIN transactions t ON t.scope_key=o.scope_key AND t.wallet_id=w.id AND CAST(t.id AS TEXT)=o.entity_id
              AND t.operation_id=o.operation_id
           WHERE o.scope_key=:scope AND substr(o.scope_key,1,8)='ACCOUNT:'
             AND w.is_shared=1 AND (w.shared_role='OWNER' OR
                 (w.shared_role='EDITOR' AND t.created_by_user_id=:subject))
             AND o.entity_type='TRANSACTION' AND o.status IN ('PENDING','FAILED')
             AND o.retry_count<:maxRetries AND o.last_error IS NOT 'PERMISSION_DENIED'
           ORDER BY o.created_at_epoch_ms,o.operation_id""",
    )
    suspend fun getRetryable(scope: String, subject: String, maxRetries: Int): List<SyncOutboxEntity>

    @Query("SELECT * FROM sync_outbox WHERE scope_key=:scope AND operation_id=:op")
    suspend fun getOwnedOutbox(scope: String, op: String): SyncOutboxEntity?

    // Integrity-only booleans: reserve provider-global identifiers without exposing
    // any other owner's row, scope, metadata, wallet or queue status.
    @Query(
        "SELECT EXISTS(SELECT 1 FROM transactions WHERE operation_id=:op) " +
            "OR EXISTS(SELECT 1 FROM sync_outbox WHERE operation_id=:op)",
    )
    suspend fun hasOperationReservation(op: String): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM sync_outbox WHERE operation_id=:op)")
    suspend fun hasOutboxReservation(op: String): Boolean

    @Update(onConflict = OnConflictStrategy.ABORT)
    suspend fun updateOutbox(entity: SyncOutboxEntity): Int

    @Query("SELECT * FROM wallets WHERE scope_key=:scope AND is_shared=1")
    suspend fun getOwnedWallets(scope: String): List<WalletEntity>

    @Query("SELECT * FROM transactions WHERE scope_key=:scope AND id=:id AND wallet_id=:walletId")
    suspend fun getOwnedTransaction(scope: String, id: Long, walletId: Long): TransactionEntity?

    @Query(
        """SELECT COUNT(*) FROM sync_outbox o WHERE o.scope_key=:scope
              AND o.status IN ('PENDING','FAILED') AND EXISTS (SELECT 1 FROM wallets w
              WHERE w.scope_key=o.scope_key AND w.remote_id=o.wallet_remote_id
                 AND w.is_shared=1 AND w.shared_role IN ('OWNER','EDITOR','VIEWER'))""",
    )
    fun observeOwnedPendingCount(scope: String): Flow<Int>

    @Query("SELECT COUNT(*) FROM sync_outbox WHERE scope_key=:scope AND status IN ('PENDING','FAILED')")
    suspend fun countUnresolvedOwned(scope: String): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertOutbox(item: SyncOutboxEntity)

    @Query(
        """UPDATE wallets SET shared_role=NULL WHERE scope_key=:scope AND remote_id=:remoteId
            AND substr(scope_key,1,8)='ACCOUNT:' AND is_shared=1""",
    )
    suspend fun withholdMembership(scope: String, remoteId: String): Int

    @Query(
        """UPDATE transactions SET remote_id=:remoteId,sync_status='SYNCED',
           created_by_user_id=COALESCE(:serverAuthor,created_by_user_id),
           created_by_name=COALESCE(:serverName,created_by_name),
           updated_at_epoch_ms=MAX(updated_at_epoch_ms,:serverVersion)
           WHERE id=:id AND scope_key=:scope AND wallet_id=:walletId AND operation_id=:operationId
             AND updated_at_epoch_ms=:txVersion AND deleted_at_epoch_ms IS :deletedAt
             AND sync_status IN ('PENDING','FAILED')
             AND EXISTS (SELECT 1 FROM wallets w WHERE w.id=:walletId AND w.scope_key=:scope
                 AND w.remote_id=:walletRemoteId AND w.is_shared=1
                 AND (w.shared_role='OWNER' OR
                     (w.shared_role='EDITOR' AND transactions.created_by_user_id=:subject)))
             AND EXISTS (SELECT 1 FROM ledger_control WHERE id=1 AND phase='IDLE' AND epoch=:epoch)""",
    )
    suspend fun acknowledgeTransaction(
        scope: String, subject: String, epoch: String, walletId: Long, walletRemoteId: String,
        id: Long, operationId: String, txVersion: Long, deletedAt: Long?, remoteId: String,
        serverAuthor: String?, serverName: String?, serverVersion: Long,
    ): Int

    @Query(
        """UPDATE transactions SET sync_status='FAILED'
            WHERE scope_key=:scope AND wallet_id=:walletId AND id=:id AND operation_id=:operationId
              AND updated_at_epoch_ms=:txVersion AND deleted_at_epoch_ms IS :deletedAt
              AND sync_status IN ('PENDING','FAILED')
              AND EXISTS (SELECT 1 FROM ledger_control WHERE id=1 AND phase='IDLE' AND epoch=:epoch)""",
    )
    suspend fun failOwnedTransaction(
        scope: String, walletId: Long, id: Long, operationId: String, txVersion: Long,
        deletedAt: Long?, epoch: String,
    ): Int

    @Query(
        """UPDATE sync_outbox SET status='FAILED',last_error=:errorCode,retry_count=:retryCount+1,
              updated_at_epoch_ms=:failedAt
           WHERE operation_id=:operationId AND scope_key=:scope AND entity_type='TRANSACTION'
             AND entity_id=:entityId AND wallet_remote_id=:walletRemoteId AND action=:expectedAction
             AND payload_json=:expectedPayload AND status=:expectedStatus AND updated_at_epoch_ms=:expectedVersion
             AND retry_count=:retryCount""",
    )
    suspend fun failOwnedOutbox(
        scope: String, operationId: String, entityId: String, walletRemoteId: String,
        expectedAction: String, expectedPayload: String, expectedStatus: String, expectedVersion: Long,
        retryCount: Int, errorCode: String, failedAt: Long,
    ): Int

    @Query(
        """UPDATE sync_outbox SET status='SYNCED',last_error=NULL,updated_at_epoch_ms=:ackAt
           WHERE operation_id=:operationId AND scope_key=:scope AND entity_type='TRANSACTION'
             AND entity_id=:entityId AND wallet_remote_id=:walletRemoteId AND action=:expectedAction
             AND payload_json=:expectedPayload AND status=:expectedStatus AND updated_at_epoch_ms=:expectedVersion
             AND retry_count=:retryCount""",
    )
    suspend fun acknowledgeOutbox(
        scope: String, operationId: String, entityId: String, walletRemoteId: String,
        expectedAction: String, expectedPayload: String, expectedStatus: String, expectedVersion: Long,
        retryCount: Int, ackAt: Long,
    ): Int
}
