package com.notepay.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/** Local only. Keep the draft key after deletion or restore so a stale form cannot recreate a debt. */
@Entity(
    tableName = "debt_create_receipts",
    foreignKeys = [
        ForeignKey(
            entity = DebtEntity::class,
            parentColumns = ["id"],
            childColumns = ["debt_id"],
            onDelete = ForeignKey.SET_NULL,
        ),
    ],
    indices = [Index("debt_id")],
)
data class DebtCreateReceiptEntity(
    @PrimaryKey @ColumnInfo(name = "draft_id") val draftId: String,
    @ColumnInfo(name = "debt_id") val debtId: Long?,
    @ColumnInfo(name = "payload_hash") val payloadHash: String,
)
