package com.notepay.data.local

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import com.notepay.data.local.dao.ScopedLedgerDao
import com.notepay.data.local.dao.LedgerControlDao
import com.notepay.data.local.dao.SharedSyncCursorDao
import com.notepay.data.local.entity.LedgerControlEntity
import com.notepay.data.local.entity.SharedSyncCursorEntity
import com.notepay.data.local.dao.TransactionDao
import com.notepay.data.local.dao.WalletDao
import com.notepay.data.local.dao.BillSplitDao
import com.notepay.data.local.dao.SubscriptionDao
import com.notepay.data.local.dao.DebtDao
import com.notepay.data.local.dao.SyncOutboxDao
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import com.notepay.data.local.entity.BillSplitCreateReceiptEntity
import com.notepay.data.local.entity.BillSplitEntity
import com.notepay.data.local.entity.SubscriptionEntity
import com.notepay.data.local.entity.DebtEntity
import com.notepay.data.local.entity.DebtPaymentEntity
import com.notepay.data.local.entity.SyncOutboxEntity

@Database(
    entities = [
        TransactionEntity::class,
        WalletEntity::class,
        BillSplitEntity::class,
        BillSplitCreateReceiptEntity::class,
        SubscriptionEntity::class,
        DebtEntity::class,
        DebtPaymentEntity::class,
        SyncOutboxEntity::class,
        LedgerControlEntity::class,
        SharedSyncCursorEntity::class,
    ],
    version = 15,
    exportSchema = true,
)
abstract class NotePayDatabase : RoomDatabase() {
    abstract fun transactionDao(): TransactionDao
    abstract fun walletDao(): WalletDao
    abstract fun billSplitDao(): BillSplitDao
    abstract fun subscriptionDao(): SubscriptionDao
    abstract fun debtDao(): DebtDao
    abstract fun syncOutboxDao(): SyncOutboxDao
    abstract fun scopedLedgerDao(): ScopedLedgerDao
    abstract fun ledgerControlDao(): LedgerControlDao
    abstract fun sharedSyncCursorDao(): SharedSyncCursorDao

    companion object {
        const val DB_NAME = "notepay.db"

        // Register this callback with the real v15 builder only in the complete integration.
        val LEDGER_CONTROL_CREATE_CALLBACK = object : RoomDatabase.Callback() {
            override fun onCreate(db: SupportSQLiteDatabase) {
                MigrationLedgerScopeV15.seedLedgerControl(db)
            }
        }

        val MIGRATION_14_15 = object : androidx.room.migration.Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) = MigrationLedgerScopeV15.run(db)
        }

        val MIGRATION_1_2 = object : androidx.room.migration.Migration(1, 2) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE wallets ADD COLUMN budget_limit_cents INTEGER")
            }
        }

        val MIGRATION_2_3 = object : androidx.room.migration.Migration(2, 3) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE wallets ADD COLUMN linked_package_name TEXT")
                db.execSQL("ALTER TABLE wallets ADD COLUMN bank_bin TEXT")
                db.execSQL("ALTER TABLE wallets ADD COLUMN account_number TEXT")
                db.execSQL("ALTER TABLE wallets ADD COLUMN account_name TEXT")

                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `bill_splits` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `transaction_id` INTEGER NOT NULL,
                        `debtor_name` TEXT NOT NULL,
                        `amount_cents` INTEGER NOT NULL,
                        `is_paid` INTEGER NOT NULL,
                        `memo_code` TEXT NOT NULL,
                        `paid_at` INTEGER,
                        `created_at` INTEGER NOT NULL,
                        FOREIGN KEY(`transaction_id`) REFERENCES `transactions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                """.trimIndent())

                db.execSQL("CREATE INDEX IF NOT EXISTS `index_bill_splits_transaction_id` ON `bill_splits` (`transaction_id`)")
            }
        }

        val MIGRATION_3_4 = object : androidx.room.migration.Migration(3, 4) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                // Thêm cột is_auto_capture vào bảng transactions
                db.execSQL("ALTER TABLE transactions ADD COLUMN is_auto_capture INTEGER NOT NULL DEFAULT 0")

                // Tạo bảng subscriptions mới
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `subscriptions` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `name` TEXT NOT NULL,
                        `amount_cents` INTEGER NOT NULL,
                        `category` TEXT NOT NULL,
                        `next_due_date` INTEGER NOT NULL,
                        `repeat_months` INTEGER NOT NULL,
                        `remind_days_before` INTEGER NOT NULL,
                        `note` TEXT NOT NULL DEFAULT '',
                        `is_active` INTEGER NOT NULL DEFAULT 1,
                        `created_at` INTEGER NOT NULL
                    )
                """.trimIndent())
            }
        }

        val MIGRATION_4_5 = object : androidx.room.migration.Migration(4, 5) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                // Thêm cột is_internal_transfer phục vụ cơ chế lọc chặn trùng lặp dòng tiền nội bộ (Case 7)
                db.execSQL("ALTER TABLE transactions ADD COLUMN is_internal_transfer INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_5_6 = object : androidx.room.migration.Migration(5, 6) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `debts` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `person_name` TEXT NOT NULL,
                        `phone_number` TEXT,
                        `type` TEXT NOT NULL,
                        `original_amount_cents` INTEGER NOT NULL,
                        `wallet_id` INTEGER,
                        `created_at` INTEGER NOT NULL,
                        `due_date` INTEGER,
                        `note` TEXT NOT NULL DEFAULT '',
                        `is_settled` INTEGER NOT NULL DEFAULT 0,
                        FOREIGN KEY(`wallet_id`) REFERENCES `wallets`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL
                    )
                """.trimIndent())

                db.execSQL("CREATE INDEX IF NOT EXISTS `index_debts_person_name` ON `debts` (`person_name`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_debts_wallet_id` ON `debts` (`wallet_id`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_debts_is_settled` ON `debts` (`is_settled`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_debts_due_date` ON `debts` (`due_date`)")

                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `debt_payments` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `debt_id` INTEGER NOT NULL,
                        `amount_cents` INTEGER NOT NULL,
                        `wallet_id` INTEGER,
                        `paid_at` INTEGER NOT NULL,
                        `note` TEXT NOT NULL DEFAULT '',
                        `transaction_id` INTEGER,
                        FOREIGN KEY(`debt_id`) REFERENCES `debts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE,
                        FOREIGN KEY(`transaction_id`) REFERENCES `transactions`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL
                    )
                """.trimIndent())

                db.execSQL("CREATE INDEX IF NOT EXISTS `index_debt_payments_debt_id` ON `debt_payments` (`debt_id`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_debt_payments_transaction_id` ON `debt_payments` (`transaction_id`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_debt_payments_paid_at` ON `debt_payments` (`paid_at`)")
            }
        }
        val MIGRATION_6_7 = object : androidx.room.migration.Migration(6, 7) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE transactions ADD COLUMN transfer_group_id TEXT")
            }
        }
        val MIGRATION_7_8 = object : androidx.room.migration.Migration(7, 8) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE wallets ADD COLUMN wallet_type TEXT NOT NULL DEFAULT 'CASH'")
                db.execSQL("ALTER TABLE wallets ADD COLUMN account_nature TEXT NOT NULL DEFAULT 'ASSET'")
                db.execSQL("ALTER TABLE wallets ADD COLUMN currency_code TEXT NOT NULL DEFAULT 'VND'")
                db.execSQL("ALTER TABLE wallets ADD COLUMN credit_limit_cents INTEGER")
                db.execSQL("ALTER TABLE wallets ADD COLUMN is_archived INTEGER NOT NULL DEFAULT 0")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_wallets_is_archived ON wallets (is_archived)")
            }
        }
        val MIGRATION_8_9 = object : androidx.room.migration.Migration(8, 9) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE wallets ADD COLUMN purpose TEXT NOT NULL DEFAULT 'PERSONAL'")
                db.execSQL("ALTER TABLE wallets ADD COLUMN target_amount_cents INTEGER")
                db.execSQL("ALTER TABLE wallets ADD COLUMN target_date_epoch_day INTEGER")
                db.execSQL("ALTER TABLE wallets ADD COLUMN include_in_total_balance INTEGER NOT NULL DEFAULT 1")
            }
        }
        val MIGRATION_9_10 = object : androidx.room.migration.Migration(9, 10) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE wallets ADD COLUMN remote_id TEXT")
                db.execSQL("ALTER TABLE wallets ADD COLUMN is_shared INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE wallets ADD COLUMN sync_status TEXT NOT NULL DEFAULT 'LOCAL_ONLY'")
                db.execSQL("ALTER TABLE wallets ADD COLUMN shared_role TEXT")
                db.execSQL("ALTER TABLE wallets ADD COLUMN updated_at_epoch_ms INTEGER NOT NULL DEFAULT 0")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_wallets_remote_id` ON `wallets` (`remote_id`)")

                db.execSQL("ALTER TABLE transactions ADD COLUMN remote_id TEXT")
                db.execSQL("ALTER TABLE transactions ADD COLUMN operation_id TEXT")
                db.execSQL("ALTER TABLE transactions ADD COLUMN sync_status TEXT NOT NULL DEFAULT 'LOCAL_ONLY'")
                db.execSQL("ALTER TABLE transactions ADD COLUMN created_by_user_id TEXT")
                db.execSQL("ALTER TABLE transactions ADD COLUMN created_by_name TEXT")
                db.execSQL("ALTER TABLE transactions ADD COLUMN updated_at_epoch_ms INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE transactions ADD COLUMN deleted_at_epoch_ms INTEGER")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_remote_id` ON `transactions` (`remote_id`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_operation_id` ON `transactions` (`operation_id`)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `sync_outbox` (
                        `operation_id` TEXT NOT NULL,
                        `entity_type` TEXT NOT NULL,
                        `entity_id` TEXT NOT NULL,
                        `wallet_remote_id` TEXT NOT NULL,
                        `action` TEXT NOT NULL,
                        `payload_json` TEXT NOT NULL,
                        `status` TEXT NOT NULL DEFAULT 'PENDING',
                        `retry_count` INTEGER NOT NULL DEFAULT 0,
                        `last_error` TEXT,
                        `created_at_epoch_ms` INTEGER NOT NULL,
                        `updated_at_epoch_ms` INTEGER NOT NULL,
                        PRIMARY KEY(`operation_id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_sync_outbox_status_created_at_epoch_ms` ON `sync_outbox` (`status`, `created_at_epoch_ms`)",
                )
            }
        }
        val MIGRATION_10_11 = object : androidx.room.migration.Migration(10, 11) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                MigrationSyncKeyDedup.run(db)
                db.execSQL("DROP INDEX IF EXISTS `index_transactions_remote_id`")
                db.execSQL("DROP INDEX IF EXISTS `index_transactions_operation_id`")
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_transactions_remote_id` ON `transactions` (`remote_id`)",
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_transactions_operation_id` ON `transactions` (`operation_id`)",
                )
            }
        }
        val MIGRATION_11_12 = object : androidx.room.migration.Migration(11, 12) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_transactions_transfer_group_id` ON `transactions` (`transfer_group_id`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_transactions_wallet_id_deleted_at_epoch_ms_occurred_at` " +
                        "ON `transactions` (`wallet_id`, `deleted_at_epoch_ms`, `occurred_at`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_transactions_deleted_at_epoch_ms_occurred_at` " +
                        "ON `transactions` (`deleted_at_epoch_ms`, `occurred_at`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_bill_splits_is_paid` ON `bill_splits` (`is_paid`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_bill_splits_memo_code` ON `bill_splits` (`memo_code`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_subscriptions_is_active_next_due_date` " +
                        "ON `subscriptions` (`is_active`, `next_due_date`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_wallets_is_shared` ON `wallets` (`is_shared`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_debt_payments_wallet_id` ON `debt_payments` (`wallet_id`)",
                )
            }
        }
        val MIGRATION_12_13 = object : androidx.room.migration.Migration(12, 13) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `bill_splits` ADD COLUMN `reconciliation_tx_id` INTEGER")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_bill_splits_reconciliation_tx_id` " +
                        "ON `bill_splits` (`reconciliation_tx_id`)",
                )
            }
        }
        val MIGRATION_13_14 = object : androidx.room.migration.Migration(13, 14) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `bill_split_create_receipts` (
                        `request_id` TEXT NOT NULL,
                        `transaction_id` INTEGER NOT NULL,
                        `payload_hash` TEXT NOT NULL,
                        PRIMARY KEY(`request_id`),
                        FOREIGN KEY(`transaction_id`) REFERENCES `transactions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_bill_split_create_receipts_transaction_id` " +
                        "ON `bill_split_create_receipts` (`transaction_id`)",
                )
            }
        }
    }
}
