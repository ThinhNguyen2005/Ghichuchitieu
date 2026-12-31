package com.notepay.data.local.dao

import androidx.room.Dao
import androidx.room.Query
import com.notepay.data.local.entity.LedgerControlEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface LedgerControlDao {
    @Query("SELECT * FROM ledger_control WHERE id=1")
    suspend fun read(): LedgerControlEntity?

    @Query("SELECT * FROM ledger_control WHERE id=1")
    fun observe(): Flow<LedgerControlEntity?>

    // Deliberately conservative first-stage portable backup/restore: no cloud,
    // quarantined, ambiguous or unresolved rows are repackaged as personal.
    @Query(
        "SELECT EXISTS(SELECT 1 FROM wallets WHERE scope_key!='LOCAL' OR remote_id IS NOT NULL " +
            "OR is_shared!=0 OR shared_role IS NOT NULL OR sync_status!='LOCAL_ONLY') " +
            "OR EXISTS(SELECT 1 FROM transactions WHERE scope_key!='LOCAL' OR remote_id IS NOT NULL " +
            "OR sync_status!='LOCAL_ONLY' OR created_by_user_id IS NOT NULL OR created_by_name IS NOT NULL " +
            "OR deleted_at_epoch_ms IS NOT NULL) " +
            "OR EXISTS(SELECT 1 FROM bill_splits WHERE scope_key!='LOCAL') " +
            "OR EXISTS(SELECT 1 FROM debts WHERE scope_key!='LOCAL') " +
            "OR EXISTS(SELECT 1 FROM debt_payments WHERE scope_key!='LOCAL') " +
            "OR EXISTS(SELECT 1 FROM sync_outbox)",
    )
    suspend fun hasUnsafePortableData(): Boolean

    // Must be invoked inside the same transaction as financial replacement.
    @Query(
        "UPDATE ledger_control SET epoch=:newEpoch, phase='LEDGER_COMMITTED', " +
            "restore_id=:restoreId, settings_payload=:settingsPayload, failure_code=NULL " +
            "WHERE id=1 AND epoch=:expectedEpoch AND phase='IDLE' " +
            "AND epoch!=:newEpoch AND restore_id IS NULL",
    )
    suspend fun markLedgerCommitted(
        expectedEpoch: String,
        newEpoch: String,
        restoreId: String,
        settingsPayload: String,
    ): Int

    @Query(
        "UPDATE ledger_control SET phase='SETTINGS_APPLIED', failure_code=NULL " +
            "WHERE id=1 AND epoch=:epoch AND restore_id=:restoreId AND phase='LEDGER_COMMITTED'",
    )
    suspend fun markSettingsApplied(epoch: String, restoreId: String): Int

    @Query(
        "UPDATE ledger_control SET failure_code=:failureCode " +
            "WHERE id=1 AND epoch=:epoch AND restore_id=:restoreId " +
            "AND phase IN ('LEDGER_COMMITTED','SETTINGS_APPLIED')",
    )
    suspend fun recordFailure(epoch: String, restoreId: String, failureCode: String): Int

    @Query(
        "UPDATE ledger_control SET phase='IDLE', restore_id=NULL, settings_payload=NULL, failure_code=NULL " +
            "WHERE id=1 AND epoch=:epoch AND restore_id=:restoreId AND phase='SETTINGS_APPLIED'",
    )
    suspend fun complete(epoch: String, restoreId: String): Int
}
