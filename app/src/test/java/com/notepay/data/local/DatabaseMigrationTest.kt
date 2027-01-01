package com.notepay.data.local

import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import com.notepay.data.local.entity.BillSplitEntity
import com.notepay.data.local.entity.DebtEntity
import com.notepay.data.local.entity.SubscriptionEntity
import com.notepay.data.local.entity.SyncOutboxEntity
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertFailsWith

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DatabaseMigrationTest {

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        NotePayDatabase::class.java,
        emptyList(),
        WindowsPathCompatibleOpenHelperFactory(),
    )

    @Test
    fun testMigration1To2() {
        val dbName = "migration_1_2.db"
        helper.createDatabase(dbName, 1).use { db ->
            db.execSQL(
                """
                INSERT INTO wallets (id, name, initial_balance_cents, icon_key, color_key, is_active, created_at)
                VALUES (42, 'Ví Tiết Kiệm', 100000, 'bank', 'secondary', 0, 1000)
                """.trimIndent(),
            )
        }

        val db = helper.runMigrationsAndValidate(dbName, 2, true, NotePayDatabase.MIGRATION_1_2)
        db.query("SELECT name, initial_balance_cents, budget_limit_cents FROM wallets WHERE id = 42").use { cursor ->
            assertThat(cursor.moveToFirst()).isTrue()
            assertThat(cursor.getString(0)).isEqualTo("Ví Tiết Kiệm")
            assertThat(cursor.getLong(1)).isEqualTo(100_000L)
            assertThat(cursor.isNull(2)).isTrue()
        }
    }

    @Test
    fun testMigration2To3() {
        val dbName = "migration_2_3.db"
        helper.createDatabase(dbName, 2).use { db ->
            db.execSQL(
                """
                INSERT INTO wallets (id, name, initial_balance_cents, icon_key, color_key, is_active, budget_limit_cents, created_at)
                VALUES (42, 'Ví Tiền Mặt', 150000, 'cash', 'primary', 1, 5000000, 1000)
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO transactions (id, amount_cents, type, category, note, occurred_at, wallet_id, created_at)
                VALUES (10, 30000, 'EXPENSE', 'FOOD', 'An trua', 2000, 42, 2000)
                """.trimIndent(),
            )
        }

        val db = helper.runMigrationsAndValidate(dbName, 3, true, NotePayDatabase.MIGRATION_2_3)
        db.query("SELECT linked_package_name, bank_bin, account_number, account_name FROM wallets WHERE id = 42").use { cursor ->
            assertThat(cursor.moveToFirst()).isTrue()
            assertThat(cursor.isNull(0)).isTrue()
            assertThat(cursor.isNull(1)).isTrue()
            assertThat(cursor.isNull(2)).isTrue()
            assertThat(cursor.isNull(3)).isTrue()
        }
        db.execSQL(
            """
            INSERT INTO bill_splits (id, transaction_id, debtor_name, amount_cents, is_paid, memo_code, created_at)
            VALUES (1, 10, 'Nguyen Van A', 10000, 0, 'NP10A', 3000)
            """.trimIndent(),
        )
        db.query("SELECT debtor_name, memo_code FROM bill_splits WHERE id = 1").use { cursor ->
            assertThat(cursor.moveToFirst()).isTrue()
            assertThat(cursor.getString(0)).isEqualTo("Nguyen Van A")
            assertThat(cursor.getString(1)).isEqualTo("NP10A")
        }
    }

    @Test
    fun testMigration3To4() {
        val dbName = "migration_3_4.db"
        helper.createDatabase(dbName, 3).use { db ->
            db.execSQL(
                """
                INSERT INTO wallets (id, name, initial_balance_cents, icon_key, color_key, is_active, created_at)
                VALUES (1, 'Tiền mặt', 100000, 'cash', 'primary', 1, 1000)
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO transactions (id, amount_cents, type, category, note, occurred_at, wallet_id, created_at)
                VALUES (5, 50000, 'EXPENSE', 'FOOD', 'Bún bò', 2000, 1, 2000)
                """.trimIndent(),
            )
        }

        val db = helper.runMigrationsAndValidate(dbName, 4, true, NotePayDatabase.MIGRATION_3_4)
        db.query("SELECT note, is_auto_capture FROM transactions WHERE id = 5").use { cursor ->
            assertThat(cursor.moveToFirst()).isTrue()
            assertThat(cursor.getString(0)).isEqualTo("Bún bò")
            assertThat(cursor.getInt(1)).isEqualTo(0)
        }
        db.execSQL(
            """
            INSERT INTO subscriptions (id, name, amount_cents, category, next_due_date, repeat_months, remind_days_before, note, is_active, created_at)
            VALUES (1, 'iCloud', 1900000, 'UTILITIES', 9000, 1, 3, '', 1, 3000)
            """.trimIndent(),
        )
        db.query("SELECT name FROM subscriptions WHERE id = 1").use { cursor ->
            assertThat(cursor.moveToFirst()).isTrue()
            assertThat(cursor.getString(0)).isEqualTo("iCloud")
        }
    }

    @Test
    fun testMigration4To5() {
        val dbName = "migration_4_5.db"
        helper.createDatabase(dbName, 4).use { db ->
            db.execSQL(
                """
                INSERT INTO wallets (id, name, initial_balance_cents, icon_key, color_key, is_active, created_at)
                VALUES (2, 'TPBank', 200000, 'bank', 'secondary', 1, 1000)
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO transactions (id, amount_cents, type, category, note, occurred_at, wallet_id, created_at, is_auto_capture)
                VALUES (8, 75000, 'INCOME', 'SALARY', 'Hoàn tiền', 2500, 2, 2500, 1)
                """.trimIndent(),
            )
        }

        val db = helper.runMigrationsAndValidate(dbName, 5, true, NotePayDatabase.MIGRATION_4_5)
        db.query("SELECT is_auto_capture, is_internal_transfer FROM transactions WHERE id = 8").use { cursor ->
            assertThat(cursor.moveToFirst()).isTrue()
            assertThat(cursor.getInt(0)).isEqualTo(1)
            assertThat(cursor.getInt(1)).isEqualTo(0)
        }
    }

    @Test
    fun testMigration5To6() {
        val dbName = "migration_5_6.db"
        helper.createDatabase(dbName, 5).use { db ->
            db.execSQL(
                """
                INSERT INTO wallets (id, name, initial_balance_cents, icon_key, color_key, is_active, created_at)
                VALUES (1, 'Tiền mặt', 100000, 'cash', 'primary', 1, 1000)
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO transactions (id, amount_cents, type, category, note, occurred_at, wallet_id, created_at)
                VALUES (1, 100000, 'EXPENSE', 'OTHER', 'Cho vay', 1500, 1, 1500)
                """.trimIndent(),
            )
        }

        val db = helper.runMigrationsAndValidate(dbName, 6, true, NotePayDatabase.MIGRATION_5_6)
        db.execSQL(
            """
            INSERT INTO debts (id, person_name, phone_number, type, original_amount_cents, wallet_id, created_at, due_date, note, is_settled)
            VALUES (1, 'Tran Van Test', '0987654321', 'LEND', 50000000, 1, 1000, 2000, 'Test note', 0)
            """.trimIndent(),
        )
        db.execSQL(
            """
            INSERT INTO debt_payments (id, debt_id, amount_cents, wallet_id, paid_at, note, transaction_id)
            VALUES (1, 1, 10000000, 1, 1800, 'Tra dot 1', 1)
            """.trimIndent(),
        )
        db.query("SELECT person_name, original_amount_cents FROM debts WHERE id = 1").use { cursor ->
            assertThat(cursor.moveToFirst()).isTrue()
            assertThat(cursor.getString(0)).isEqualTo("Tran Van Test")
            assertThat(cursor.getLong(1)).isEqualTo(50_000_000L)
        }
        db.query("SELECT amount_cents FROM debt_payments WHERE debt_id = 1").use { cursor ->
            assertThat(cursor.moveToFirst()).isTrue()
            assertThat(cursor.getLong(0)).isEqualTo(10_000_000L)
        }
    }

    @Test
    fun testMigration6To7() {
        val dbName = "migration_6_7.db"
        helper.createDatabase(dbName, 6).use { db ->
            db.execSQL(
                """
                INSERT INTO wallets (id, name, initial_balance_cents, icon_key, color_key, is_active, created_at)
                VALUES (3, 'Vietcombank', 500000, 'bank', 'primary', 1, 1000)
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO transactions (id, amount_cents, type, category, note, occurred_at, wallet_id, created_at, is_auto_capture, is_internal_transfer)
                VALUES (12, 100000, 'EXPENSE', 'OTHER', 'Chuyển quỹ', 3000, 3, 3000, 0, 1)
                """.trimIndent(),
            )
        }

        val db = helper.runMigrationsAndValidate(dbName, 7, true, NotePayDatabase.MIGRATION_6_7)
        db.query("SELECT is_internal_transfer, transfer_group_id FROM transactions WHERE id = 12").use { cursor ->
            assertThat(cursor.moveToFirst()).isTrue()
            assertThat(cursor.getInt(0)).isEqualTo(1)
            assertThat(cursor.isNull(1)).isTrue()
        }
        db.execSQL("UPDATE transactions SET transfer_group_id = 'grp-6-7' WHERE id = 12")
        db.query("SELECT transfer_group_id FROM transactions WHERE id = 12").use { cursor ->
            assertThat(cursor.moveToFirst()).isTrue()
            assertThat(cursor.getString(0)).isEqualTo("grp-6-7")
        }
    }

    @Test
    fun testMigration7To8() {
        val dbName = "migration_7_8.db"
        helper.createDatabase(dbName, 7).use { db ->
            db.execSQL(
                """
                INSERT INTO wallets (id, name, initial_balance_cents, icon_key, color_key, is_active, created_at)
                VALUES (7, 'Techcombank', 1200000, 'bank', 'primary', 1, 1000)
                """.trimIndent(),
            )
        }

        val db = helper.runMigrationsAndValidate(dbName, 8, true, NotePayDatabase.MIGRATION_7_8)
        db.query(
            "SELECT wallet_type, account_nature, currency_code, credit_limit_cents, is_archived FROM wallets WHERE id = 7",
        ).use { cursor ->
            assertThat(cursor.moveToFirst()).isTrue()
            assertThat(cursor.getString(0)).isEqualTo("CASH")
            assertThat(cursor.getString(1)).isEqualTo("ASSET")
            assertThat(cursor.getString(2)).isEqualTo("VND")
            assertThat(cursor.isNull(3)).isTrue()
            assertThat(cursor.getInt(4)).isEqualTo(0)
        }
    }

    @Test
    fun testMigration8To9() {
        val dbName = "migration_8_9.db"
        helper.createDatabase(dbName, 8).use { db ->
            db.execSQL(
                """
                INSERT INTO wallets (id, name, initial_balance_cents, icon_key, color_key, is_active, created_at, wallet_type, account_nature, currency_code, is_archived)
                VALUES (11, 'Ví chính v8', 250000000, 'cash', 'primary', 1, 1000, 'CASH', 'ASSET', 'VND', 0)
                """.trimIndent(),
            )
        }

        val db = helper.runMigrationsAndValidate(dbName, 9, true, NotePayDatabase.MIGRATION_8_9)
        db.query(
            "SELECT purpose, target_amount_cents, target_date_epoch_day, include_in_total_balance FROM wallets WHERE id = 11",
        ).use { cursor ->
            assertThat(cursor.moveToFirst()).isTrue()
            assertThat(cursor.getString(0)).isEqualTo("PERSONAL")
            assertThat(cursor.isNull(1)).isTrue()
            assertThat(cursor.isNull(2)).isTrue()
            assertThat(cursor.getInt(3)).isEqualTo(1)
        }
    }

    @Test
    fun testMigration9To10() {
        val dbName = "migration_9_10.db"
        helper.createDatabase(dbName, 9).use { db ->
            db.execSQL(
                """
                INSERT INTO wallets (id, name, initial_balance_cents, icon_key, color_key, is_active, created_at, wallet_type, account_nature, currency_code, is_archived, purpose, include_in_total_balance)
                VALUES (21, 'Ví cá nhân v9', 450000000, 'cash', 'primary', 1, 1000, 'CASH', 'ASSET', 'VND', 0, 'PERSONAL', 1)
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO transactions (id, amount_cents, type, category, note, occurred_at, wallet_id, created_at)
                VALUES (31, 6500000, 'EXPENSE', 'FOOD', 'Phở bò v9', 5000, 21, 5000)
                """.trimIndent(),
            )
        }

        val db = helper.runMigrationsAndValidate(dbName, 10, true, NotePayDatabase.MIGRATION_9_10)
        db.query("SELECT is_shared, sync_status, shared_role, remote_id, updated_at_epoch_ms FROM wallets WHERE id = 21").use { cursor ->
            assertThat(cursor.moveToFirst()).isTrue()
            assertThat(cursor.getInt(0)).isEqualTo(0)
            assertThat(cursor.getString(1)).isEqualTo("LOCAL_ONLY")
            assertThat(cursor.isNull(2)).isTrue()
            assertThat(cursor.isNull(3)).isTrue()
            assertThat(cursor.getLong(4)).isEqualTo(0L)
        }
        db.query("SELECT sync_status, deleted_at_epoch_ms, operation_id FROM transactions WHERE id = 31").use { cursor ->
            assertThat(cursor.moveToFirst()).isTrue()
            assertThat(cursor.getString(0)).isEqualTo("LOCAL_ONLY")
            assertThat(cursor.isNull(1)).isTrue()
            assertThat(cursor.isNull(2)).isTrue()
        }
        db.execSQL(
            """
            INSERT INTO sync_outbox (operation_id, entity_type, entity_id, wallet_remote_id, action, payload_json, created_at_epoch_ms, updated_at_epoch_ms)
            VALUES ('op-9-10', 'TRANSACTION', '31', 'wallet-remote-1', 'UPSERT', '{}', 1000, 1000)
            """.trimIndent(),
        )
        db.query("SELECT status, retry_count FROM sync_outbox WHERE operation_id = 'op-9-10'").use { cursor ->
            assertThat(cursor.moveToFirst()).isTrue()
            assertThat(cursor.getString(0)).isEqualTo("PENDING")
            assertThat(cursor.getInt(1)).isEqualTo(0)
        }
    }

    @Test
    fun testMigration10To11_deduplicatesSyncKeysAndEnforcesUniqueIndices() {
        val dbName = "migration_10_11.db"
        helper.createDatabase(dbName, 10).use { db ->
            db.execSQL(
                """
                INSERT INTO wallets (id, name, initial_balance_cents, icon_key, color_key, is_active, created_at)
                VALUES (1, 'Shared Wallet', 100000, 'bank', 'primary', 1, 1000)
                """.trimIndent(),
            )
            // Duplicate remote_id rows -> MAX(id) = 11 should survive.
            db.execSQL(
                """
                INSERT INTO transactions (id, amount_cents, type, category, note, occurred_at, wallet_id, created_at, remote_id, operation_id, sync_status)
                VALUES (10, 12000, 'EXPENSE', 'FOOD', 'Newer remote dup', 1100, 1, 1100, 'rem-dup', 'op-new-rem', 'SYNCED')
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO transactions (id, amount_cents, type, category, note, occurred_at, wallet_id, created_at, remote_id, operation_id, sync_status)
                VALUES (11, 12000, 'EXPENSE', 'FOOD', 'Newer remote dup', 1100, 1, 1100, 'rem-dup', 'op-new-rem', 'SYNCED')
                """.trimIndent(),
            )
            // Duplicate operation_id rows -> MAX(id) = 21 should survive.
            db.execSQL(
                """
                INSERT INTO transactions (id, amount_cents, type, category, note, occurred_at, wallet_id, created_at, remote_id, operation_id, sync_status)
                VALUES (20, 22000, 'EXPENSE', 'FOOD', 'Newer op dup', 2100, 1, 2100, NULL, 'op-dup', 'PENDING')
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO transactions (id, amount_cents, type, category, note, occurred_at, wallet_id, created_at, remote_id, operation_id, sync_status)
                VALUES (21, 22000, 'EXPENSE', 'FOOD', 'Newer op dup', 2100, 1, 2100, NULL, 'op-dup', 'PENDING')
                """.trimIndent(),
            )
            // Multiple LOCAL_ONLY rows with NULL remote_id and operation_id -> both preserved.
            db.execSQL(
                """
                INSERT INTO transactions (id, amount_cents, type, category, note, occurred_at, wallet_id, created_at, remote_id, operation_id, sync_status)
                VALUES (30, 30000, 'EXPENSE', 'FOOD', 'Local 1', 3000, 1, 3000, NULL, NULL, 'LOCAL_ONLY')
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO transactions (id, amount_cents, type, category, note, occurred_at, wallet_id, created_at, remote_id, operation_id, sync_status)
                VALUES (31, 31000, 'EXPENSE', 'FOOD', 'Local 2', 3100, 1, 3100, NULL, NULL, 'LOCAL_ONLY')
                """.trimIndent(),
            )
        }

        val db = helper.runMigrationsAndValidate(dbName, 11, true, NotePayDatabase.MIGRATION_10_11)
        val survivingIds = mutableListOf<Long>()
        db.query("SELECT id FROM transactions ORDER BY id ASC").use { cursor ->
            while (cursor.moveToNext()) {
                survivingIds.add(cursor.getLong(0))
            }
        }
        assertThat(survivingIds).containsExactly(11L, 21L, 30L, 31L).inOrder()

        assertFailsWith<SQLiteConstraintException> {
            db.execSQL(
                """
                INSERT INTO transactions (amount_cents, type, category, note, occurred_at, wallet_id, created_at, remote_id, operation_id)
                VALUES (5000, 'EXPENSE', 'FOOD', 'Dup remote', 4000, 1, 4000, 'rem-dup', 'op-unique-1')
                """.trimIndent(),
            )
        }
        assertFailsWith<SQLiteConstraintException> {
            db.execSQL(
                """
                INSERT INTO transactions (amount_cents, type, category, note, occurred_at, wallet_id, created_at, remote_id, operation_id)
                VALUES (5000, 'EXPENSE', 'FOOD', 'Dup op', 4100, 1, 4100, 'rem-unique-1', 'op-dup')
                """.trimIndent(),
            )
        }
        // Multiple NULL sync keys remain allowed by SQLite unique indices.
        db.execSQL(
            """
            INSERT INTO transactions (id, amount_cents, type, category, note, occurred_at, wallet_id, created_at, remote_id, operation_id)
            VALUES (32, 32000, 'EXPENSE', 'FOOD', 'Local 3', 3200, 1, 3200, NULL, NULL)
            """.trimIndent(),
        )
        db.query("SELECT note FROM transactions WHERE id = 32").use { cursor ->
            assertThat(cursor.moveToFirst()).isTrue()
            assertThat(cursor.getString(0)).isEqualTo("Local 3")
        }
    }

    @Test
    fun testMigration11To12_createsAllEightHotQueryIndices() {
        val dbName = "migration_11_12.db"
        helper.createDatabase(dbName, 11).use { db ->
            db.execSQL(
                """
                INSERT INTO wallets (id, name, initial_balance_cents, icon_key, color_key, is_active, created_at, is_shared)
                VALUES (1, 'Shared Cash', 500000, 'cash', 'primary', 1, 1000, 1)
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO transactions (id, amount_cents, type, category, note, occurred_at, wallet_id, created_at, transfer_group_id)
                VALUES (1, 100000, 'EXPENSE', 'FOOD', 'Lunch', 2000, 1, 2000, 'grp-11-12')
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO bill_splits (id, transaction_id, debtor_name, amount_cents, is_paid, memo_code, created_at)
                VALUES (1, 1, 'Minh', 50000, 0, 'NP12', 2000)
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO subscriptions (id, name, amount_cents, category, next_due_date, repeat_months, remind_days_before, note, is_active, created_at)
                VALUES (1, 'Spotify', 5900000, 'ENTERTAINMENT', 9000, 1, 3, '', 1, 2000)
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO debts (id, person_name, type, original_amount_cents, wallet_id, created_at, note, is_settled)
                VALUES (1, 'Lan', 'LEND', 200000, 1, 2000, '', 0)
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO debt_payments (id, debt_id, amount_cents, wallet_id, paid_at, note, transaction_id)
                VALUES (1, 1, 100000, 1, 2500, '', 1)
                """.trimIndent(),
            )
        }

        val db = helper.runMigrationsAndValidate(dbName, 12, true, NotePayDatabase.MIGRATION_11_12)
        val indexNames = readIndexNames(db)
        assertThat(indexNames).containsAtLeast(
            "index_transactions_transfer_group_id",
            "index_transactions_wallet_id_deleted_at_epoch_ms_occurred_at",
            "index_transactions_deleted_at_epoch_ms_occurred_at",
            "index_bill_splits_is_paid",
            "index_bill_splits_memo_code",
            "index_subscriptions_is_active_next_due_date",
            "index_wallets_is_shared",
            "index_debt_payments_wallet_id",
        )
        db.query("SELECT transfer_group_id FROM transactions WHERE id = 1").use { cursor ->
            assertThat(cursor.moveToFirst()).isTrue()
            assertThat(cursor.getString(0)).isEqualTo("grp-11-12")
        }
    }

    @Test
    fun testMigration12To13() {
        val dbName = "migration_12_13.db"
        helper.createDatabase(dbName, 12).use { db ->
            db.execSQL(
                """
                INSERT INTO wallets (id, name, initial_balance_cents, icon_key, color_key, is_active, created_at, currency_code, is_shared, sync_status, updated_at_epoch_ms)
                VALUES (1, 'Ví chính', 0, 'wallet', 'primary', 1, 1000, 'VND', 0, 'LOCAL_ONLY', 1000)
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO transactions (id, amount_cents, type, category, note, occurred_at, wallet_id, is_auto_capture, is_internal_transfer, created_at, sync_status, updated_at_epoch_ms)
                VALUES (1, 100000, 'EXPENSE', 'FOOD', 'Bữa trưa', 2000, 1, 0, 0, 2000, 'LOCAL_ONLY', 2000)
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO bill_splits (id, transaction_id, debtor_name, amount_cents, is_paid, memo_code, paid_at, created_at)
                VALUES (1, 1, 'An', 50000, 0, 'NP1', NULL, 2500)
                """.trimIndent(),
            )
        }

        val db = helper.runMigrationsAndValidate(dbName, 13, true, NotePayDatabase.MIGRATION_12_13)
        val indexNames = readIndexNames(db)
        assertThat(indexNames).contains("index_bill_splits_reconciliation_tx_id")
        db.query("SELECT reconciliation_tx_id FROM bill_splits WHERE id = 1").use { cursor ->
            assertThat(cursor.moveToFirst()).isTrue()
            assertThat(cursor.isNull(0)).isTrue()
        }
    }

    @Test
    fun testMigration13To14PreservesReconciledRows() {
        val dbName = "migration_13_14.db"
        helper.createDatabase(dbName, 13).use { db ->
            db.execSQL(
                """
                INSERT INTO wallets (id, name, initial_balance_cents, icon_key, color_key, is_active, created_at, currency_code, is_shared, sync_status, updated_at_epoch_ms)
                VALUES (1, 'Test wallet', 0, 'wallet', 'primary', 1, 1000, 'VND', 0, 'LOCAL_ONLY', 1000)
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO transactions (id, amount_cents, type, category, note, occurred_at, wallet_id, is_auto_capture, is_internal_transfer, created_at, sync_status, updated_at_epoch_ms)
                VALUES (1, 50000, 'EXPENSE', 'FOOD', '', 2000, 1, 0, 0, 2000, 'LOCAL_ONLY', 2000),
                       (2, 20000, 'INCOME', 'OTHER', '', 2001, 1, 0, 0, 2001, 'LOCAL_ONLY', 2001)
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO bill_splits (id, transaction_id, debtor_name, amount_cents, is_paid, memo_code, paid_at, created_at, reconciliation_tx_id)
                VALUES (1, 1, 'An', 20000, 1, 'NP1', 3000, 2500, 2)
                """.trimIndent(),
            )
        }

        helper.runMigrationsAndValidate(dbName, 14, true, NotePayDatabase.MIGRATION_13_14).use { db ->
            db.query("SELECT amount_cents, is_paid, paid_at, reconciliation_tx_id FROM bill_splits").use { cursor ->
                assertThat(cursor.moveToFirst()).isTrue()
                assertThat(cursor.getLong(0)).isEqualTo(20_000L)
                assertThat(cursor.getInt(1)).isEqualTo(1)
                assertThat(cursor.getLong(2)).isEqualTo(3_000L)
                assertThat(cursor.getLong(3)).isEqualTo(2L)
            }
            db.query("SELECT request_id FROM bill_split_create_receipts").use { cursor ->
                assertThat(cursor.count).isEqualTo(0)
            }
            db.query("PRAGMA foreign_key_check").use { cursor ->
                assertThat(cursor.count).isEqualTo(0)
            }
        }
    }

    @Test
    fun migration14To15_keepsReceiptAfterDebtDeletionAndIdReuse() {
        val dbName = "migration_14_15.db"
        val insertDebt = "INSERT INTO debts (id, person_name, type, original_amount_cents, created_at, note, is_settled) " +
            "VALUES (1, 'Synthetic debt', 'LEND', 10000, 1000, '', 0)"
        helper.createDatabase(dbName, 14).use { db ->
            db.execSQL(insertDebt)
        }

        helper.runMigrationsAndValidate(dbName, 15, true, NotePayDatabase.MIGRATION_14_15).use { db ->
            db.execSQL("PRAGMA foreign_keys = ON")
            db.query("SELECT draft_id FROM debt_create_receipts").use { cursor ->
                assertThat(cursor.count).isEqualTo(0)
            }
            db.execSQL("INSERT INTO debt_create_receipts VALUES ('draft-1', 1, 'synthetic-hash')")
            assertFailsWith<SQLiteConstraintException> {
                db.execSQL("INSERT INTO debt_create_receipts VALUES ('missing-debt', 99, 'synthetic-hash')")
            }
            db.execSQL("DELETE FROM debts WHERE id = 1")
            db.execSQL(insertDebt)

            db.query("SELECT debt_id, payload_hash FROM debt_create_receipts WHERE draft_id = 'draft-1'").use { cursor ->
                assertThat(cursor.moveToFirst()).isTrue()
                assertThat(cursor.isNull(0)).isTrue()
                assertThat(cursor.getString(1)).isEqualTo("synthetic-hash")
            }
            assertFailsWith<SQLiteConstraintException> {
                db.execSQL("INSERT INTO debt_create_receipts VALUES ('draft-1', 1, 'new-hash')")
            }
        }
    }

    @Test
    fun testMigration1To15FullChain() = runTest {
        val dbName = "migration_1_to_15_full.db"
        helper.createDatabase(dbName, 1).use { db ->
            db.execSQL(
                """
                INSERT INTO wallets (id, name, initial_balance_cents, icon_key, color_key, is_active, created_at)
                VALUES (42, 'Ví Tiết Kiệm', 100000, 'bank', 'secondary', 1, 1000)
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO transactions (id, amount_cents, type, category, note, occurred_at, wallet_id, created_at)
                VALUES (100, 4500000, 'EXPENSE', 'FOOD', 'Phở sáng', 2000, 42, 2000)
                """.trimIndent(),
            )
        }

        helper.runMigrationsAndValidate(dbName, 15, true, *ALL_MIGRATIONS).close()

        val roomDb = Room.databaseBuilder(
            RuntimeEnvironment.getApplication(),
            NotePayDatabase::class.java,
            dbName,
        )
            .addMigrations(*ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        helper.closeWhenFinished(roomDb)

        val wallet = roomDb.walletDao().getById(42L)
        assertThat(wallet).isNotNull()
        assertThat(wallet?.name).isEqualTo("Ví Tiết Kiệm")
        assertThat(wallet?.isShared).isFalse()
        assertThat(wallet?.syncStatus).isEqualTo("LOCAL_ONLY")

        val tx = roomDb.transactionDao().getById(100L)
        assertThat(tx).isNotNull()
        assertThat(tx?.note).isEqualTo("Phở sáng")
        assertThat(tx?.transferGroupId).isNull()

        roomDb.billSplitDao().upsert(
            BillSplitEntity(
                transactionId = 100L,
                debtorName = "An",
                amountCents = 22_500_00L,
                memoCode = "NP100",
                createdAt = 3_000L,
            ),
        )
        roomDb.subscriptionDao().upsert(
            SubscriptionEntity(
                name = "YouTube",
                amountCents = 79_000_00L,
                category = "ENTERTAINMENT",
                nextDueDate = 10_000L,
                repeatMonths = 1,
                remindDaysBefore = 3,
                createdAt = 3_000L,
            ),
        )
        roomDb.debtDao().insertDebt(
            DebtEntity(
                personName = "Bình",
                type = "LEND",
                originalAmountCents = 500_000_00L,
                walletId = 42L,
                createdAt = 3_000L,
            ),
        )
        roomDb.syncOutboxDao().upsert(
            SyncOutboxEntity(
                operationId = "op-full-chain",
                entityType = SyncOutboxEntity.ENTITY_TYPE_TRANSACTION,
                entityId = "100",
                walletRemoteId = "rem-wallet",
                action = SyncOutboxEntity.ACTION_UPSERT,
                payloadJson = "{}",
                createdAtEpochMs = 3_000L,
                updatedAtEpochMs = 3_000L,
            ),
        )

        assertThat(roomDb.billSplitDao().getByMemoCode("NP100")).isNotNull()
        assertThat(roomDb.subscriptionDao().getAll()).hasSize(1)
        assertThat(roomDb.debtDao().getAllDebts()).hasSize(1)
        assertThat(roomDb.syncOutboxDao().getByOperationId("op-full-chain")).isNotNull()
    }

    private fun readIndexNames(db: SupportSQLiteDatabase): Set<String> {
        val names = mutableSetOf<String>()
        db.query("SELECT name FROM sqlite_master WHERE type = 'index'").use { cursor ->
            while (cursor.moveToNext()) {
                names.add(cursor.getString(0))
            }
        }
        return names
    }

    private companion object {
        val ALL_MIGRATIONS: Array<Migration> = arrayOf(
            NotePayDatabase.MIGRATION_1_2,
            NotePayDatabase.MIGRATION_2_3,
            NotePayDatabase.MIGRATION_3_4,
            NotePayDatabase.MIGRATION_4_5,
            NotePayDatabase.MIGRATION_5_6,
            NotePayDatabase.MIGRATION_6_7,
            NotePayDatabase.MIGRATION_7_8,
            NotePayDatabase.MIGRATION_8_9,
            NotePayDatabase.MIGRATION_9_10,
            NotePayDatabase.MIGRATION_10_11,
            NotePayDatabase.MIGRATION_11_12,
            NotePayDatabase.MIGRATION_12_13,
            NotePayDatabase.MIGRATION_13_14,
            NotePayDatabase.MIGRATION_14_15,
        )
    }

    /**
     * Workaround for androidx.sqlite 2.6.2 `SupportSQLiteDriver.open`, which compares paths using
     * `substringAfterLast('/')` and fails on Windows Robolectric backslash paths.
     */
    private class WindowsPathCompatibleOpenHelperFactory(
        private val delegate: SupportSQLiteOpenHelper.Factory = FrameworkSQLiteOpenHelperFactory(),
    ) : SupportSQLiteOpenHelper.Factory {
        override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
            val inner = delegate.create(configuration)
            val expectedPath = configuration.name?.let { name ->
                configuration.context.getDatabasePath(name).absolutePath
            }
            return object : SupportSQLiteOpenHelper by inner {
                override val databaseName: String?
                    get() = expectedPath ?: inner.databaseName
            }
        }
    }
}
