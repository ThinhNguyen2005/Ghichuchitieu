package com.notepay.data.local.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import com.notepay.data.local.entity.SharedSyncCursorEntity

/** Caller must bind verified actor ownership + ledger epoch in its enclosing transaction. */
@Dao
interface SharedSyncCursorDao {
    @Query(
        "SELECT * FROM shared_sync_cursors WHERE owner_scope=:ownerScope AND wallet_remote_id=:walletRemoteId",
    )
    suspend fun read(ownerScope: String, walletRemoteId: String): SharedSyncCursorEntity?

    @Upsert
    suspend fun upsert(cursor: SharedSyncCursorEntity)

    @Query("DELETE FROM shared_sync_cursors WHERE owner_scope=:ownerScope AND wallet_remote_id=:walletRemoteId")
    suspend fun delete(ownerScope: String, walletRemoteId: String)
}
