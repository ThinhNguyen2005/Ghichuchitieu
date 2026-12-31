package com.notepay.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Upsert
import com.notepay.data.local.entity.BillSplitCreateReceiptEntity
import com.notepay.data.local.entity.BillSplitEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface BillSplitDao {
    @Query("SELECT * FROM bill_splits")
    suspend fun getAll(): List<BillSplitEntity>

    @Query("DELETE FROM bill_splits")
    suspend fun deleteAll()


    @Query("SELECT * FROM bill_splits ORDER BY created_at DESC")
    fun observeAll(): Flow<List<BillSplitEntity>>

    @Query("SELECT * FROM bill_splits WHERE transaction_id = :transactionId ORDER BY created_at DESC")
    fun observeByTransaction(transactionId: Long): Flow<List<BillSplitEntity>>

    @Query("SELECT * FROM bill_splits WHERE is_paid = 0 ORDER BY created_at DESC")
    fun observeUnpaid(): Flow<List<BillSplitEntity>>

    @Query("SELECT * FROM bill_splits WHERE is_paid = 1 ORDER BY paid_at DESC")
    fun observePaid(): Flow<List<BillSplitEntity>>

    @Query("SELECT * FROM bill_splits WHERE memo_code = :memoCode LIMIT 1")
    suspend fun getByMemoCode(memoCode: String): BillSplitEntity?

    @Query("SELECT * FROM bill_splits WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): BillSplitEntity?

    @Upsert
    suspend fun upsert(entity: BillSplitEntity): Long

    @Upsert
    suspend fun upsertAll(entities: List<BillSplitEntity>)

    @Query("SELECT * FROM bill_split_create_receipts WHERE request_id = :requestId")
    suspend fun getCreateReceipt(requestId: String): BillSplitCreateReceiptEntity?

    @Insert
    suspend fun insertCreateReceipt(receipt: BillSplitCreateReceiptEntity)

    @Insert
    suspend fun insertAll(entities: List<BillSplitEntity>)

    @Query("DELETE FROM bill_splits WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("UPDATE bill_splits SET is_paid = 1, paid_at = :paidAt WHERE id = :id AND is_paid = 0")
    suspend fun markAsPaid(id: Long, paidAt: Long): Int

    @Query(
        "UPDATE bill_splits SET is_paid = 1, paid_at = :paidAt, reconciliation_tx_id = :reconciliationTxId " +
            "WHERE id = :id AND is_paid = 0",
    )
    suspend fun markAsPaidWithReconciliation(
        id: Long,
        paidAt: Long,
        reconciliationTxId: Long,
    ): Int

    @Query("SELECT COUNT(*) FROM bill_splits WHERE reconciliation_tx_id = :reconciliationTxId")
    suspend fun countByReconciliationTxId(reconciliationTxId: Long): Int

    @Query("SELECT EXISTS(SELECT 1 FROM bill_splits WHERE reconciliation_tx_id IS NOT NULL AND (transaction_id = :txId OR reconciliation_tx_id = :txId))")
    suspend fun hasReconciliationForTransaction(txId: Long): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM bill_splits AS b JOIN transactions AS t ON t.id = b.transaction_id OR t.id = b.reconciliation_tx_id WHERE b.reconciliation_tx_id IS NOT NULL AND t.wallet_id = :walletId)")
    suspend fun hasReconciliationForWallet(walletId: Long): Boolean

}
