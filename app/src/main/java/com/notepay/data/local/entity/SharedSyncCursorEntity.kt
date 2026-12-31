package com.notepay.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity

/** A cursor belongs to a verified Supabase account and its remote wallet. */
@Entity(tableName = "shared_sync_cursors", primaryKeys = ["owner_scope", "wallet_remote_id"])
data class SharedSyncCursorEntity(
    @ColumnInfo(name = "owner_scope") val ownerScope: String,
    @ColumnInfo(name = "wallet_remote_id") val walletRemoteId: String,
    @ColumnInfo(name = "updated_at_epoch_ms") val updatedAtEpochMs: Long,
    @ColumnInfo(name = "updated_remote_id") val updatedRemoteId: String,
)
