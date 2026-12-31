package com.notepay.data.local

import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import com.notepay.domain.model.Wallet
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Seed data khi DB tạo lần đầu:
 *  - 1 ví mặc định "Tiền mặt"
 *
 * Chèn đồng bộ ngay trong onCreate(db) để tránh race condition trước truy vấn đầu tiên.
 */
@Singleton
class SeedCallback @Inject constructor() : RoomDatabase.Callback() {

    override fun onCreate(db: SupportSQLiteDatabase) {
        super.onCreate(db)
        val wallet = Wallet.default()
        val nowMs = System.currentTimeMillis()
        db.execSQL(
            """
            INSERT INTO wallets (
                name,
                initial_balance_cents,
                icon_key,
                color_key,
                is_active,
                created_at,
                wallet_type,
                account_nature,
                currency_code,
                is_archived,
                purpose,
                include_in_total_balance,
                is_shared,
                sync_status,
                updated_at_epoch_ms,
                scope_key
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            arrayOf<Any>(
                wallet.name,
                wallet.initialBalance.amountInCents,
                wallet.iconKey,
                wallet.colorKey,
                if (wallet.isActive) 1 else 0,
                nowMs,
                wallet.type.name,
                wallet.nature.name,
                wallet.currencyCode,
                if (wallet.isArchived) 1 else 0,
                wallet.purpose.name,
                if (wallet.includeInTotalBalance) 1 else 0,
                if (wallet.isShared) 1 else 0,
                wallet.syncStatus.name,
                wallet.updatedAtEpochMs,
                "LOCAL",
            ),
        )
    }
}
