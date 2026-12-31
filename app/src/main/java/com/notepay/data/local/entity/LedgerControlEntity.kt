package com.notepay.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Exactly one row (id 1), seeded only during new DB creation or 14->15 migration.
 * Never imported/exported; epoch survives process death. Restore marker and
 * ledger replacement must be committed in the same Room transaction.
 */
@Entity(tableName = "ledger_control")
data class LedgerControlEntity(
    @PrimaryKey val id: Int = 1,
    val epoch: String,
    val phase: String,
    @ColumnInfo(name = "restore_id") val restoreId: String? = null,
    @ColumnInfo(name = "settings_payload") val settingsPayload: String? = null,
    @ColumnInfo(name = "failure_code") val failureCode: String? = null,
)
