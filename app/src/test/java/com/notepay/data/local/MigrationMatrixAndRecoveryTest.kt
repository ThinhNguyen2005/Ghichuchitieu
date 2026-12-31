package com.notepay.data.local

import android.content.ContentValues
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import com.notepay.data.local.entity.BillSplitCreateReceiptEntity
import com.notepay.data.local.entity.BillSplitEntity
import com.notepay.data.local.entity.DebtCreateReceiptEntity
import com.notepay.data.local.entity.DebtEntity
import com.notepay.data.local.entity.DebtPaymentEntity
import com.notepay.data.local.entity.SubscriptionEntity
import com.notepay.data.local.entity.SyncOutboxEntity
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertFailsWith

/**
 * Verifies the full supported Room migration matrix (v1..v14 -> v15)
 * using synthetic fixtures only, including integrity checks, balance consistency,
 * relational links, sync outbox preservation, and close/reopen persistence.
 * Legacy rows must not acquire fabricated reconciliation links or create receipts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MigrationMatrixAndRecoveryTest {

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        NotePayDatabase::class.java,
        emptyList(),
        WindowsPathCompatibleOpenHelperFactory(),
    )

    @Test
    fun migrationMatrix_everySupportedVersionUpgradesToV15WithIntegrityAndReopenConsistency() = runTest {
        val context = RuntimeEnvironment.getApplication()
        for (fromVersion in 1 until TARGET_SCHEMA_VERSION) {
            val dbName = "migration_matrix_v${fromVersion}_to_${TARGET_SCHEMA_VERSION}.db"
            try {
                helper.createDatabase(dbName, fromVersion).use { db ->
                    seedLegacyData(db, fromVersion)
                }

                val migrations = ALL_MIGRATIONS.copyOfRange(fromVersion - 1, ALL_MIGRATIONS.size)
                helper.runMigrationsAndValidate(
                    dbName,
                    TARGET_SCHEMA_VERSION,
                    true,
                    *migrations,
                ).use { migratedDb ->
                    assertSqliteIntegrityAndForeignKeys(migratedDb, "v$fromVersion -> v$TARGET_SCHEMA_VERSION")
                }

                openRoomDatabase(dbName).let { firstOpen ->
                    try {
                        assertMigratedSnapshot(firstOpen, fromVersion)
                    } finally {
                        firstOpen.close()
                    }
                }

                // Reopen from disk to simulate process recreation and verify durability.
                openRoomDatabase(dbName).let { reopened ->
                    try {
                        assertMigratedSnapshot(reopened, fromVersion)
                    } finally {
                        reopened.close()
                    }
                }
            } finally {
                context.deleteDatabase(dbName)
            }
        }
    }

    @Test
    fun migrationFromV10ToV15_deduplicatesSyncKeysAndPreservesOutboxAfterReopen() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val dbName = "migration_v10_dedup_reopen.db"
        try {
            helper.createDatabase(dbName, 10).use { db ->
                seedV10DedupFixture(db)
            }

            val migrations = ALL_MIGRATIONS.copyOfRange(9, ALL_MIGRATIONS.size)
            helper.runMigrationsAndValidate(dbName, TARGET_SCHEMA_VERSION, true, *migrations).use { migratedDb ->
                assertSqliteIntegrityAndForeignKeys(migratedDb, "v10 dedup -> v$TARGET_SCHEMA_VERSION")
                assertUniqueSyncKeyConstraints(migratedDb)
            }

            openRoomDatabase(dbName).let { firstOpen ->
                try {
                    assertV10DedupSnapshot(firstOpen)
                } finally {
                    firstOpen.close()
                }
            }

            openRoomDatabase(dbName).let { reopened ->
                try {
                    assertV10DedupSnapshot(reopened)
                } finally {
                    reopened.close()
                }
            }
        } finally {
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun migrationV10_ambiguousLinkedDuplicateAbortsWithoutDeletingEitherRow() =
        assertV10MigrationRollback("linked") { db ->
            db.execSQL("UPDATE transactions SET amount_cents = 23000 WHERE id = 20")
        }

    @Test
    fun migrationV10_unlinkedCrossWalletDuplicateAbortsWithoutDeletingEitherRow() =
        assertV10MigrationRollback("cross_wallet") { db ->
            db.execSQL("DELETE FROM debt_payments WHERE transaction_id = 20")
            db.execSQL("DELETE FROM sync_outbox WHERE entity_id = '20'")
            db.execSQL("UPDATE transactions SET wallet_id = 1 WHERE id = 20")
        }

    @Test
    fun migrationV10_blankIdentityDoesNotProveDuplicate() =
        assertV10MigrationRollback("blank_identity") { db ->
            db.execSQL("UPDATE transactions SET remote_id = '', operation_id = '' WHERE id IN (20, 21)")
            db.execSQL("DELETE FROM debt_payments WHERE transaction_id = 20")
            db.execSQL("DELETE FROM sync_outbox WHERE entity_id = '20'")
        }

    @Test
    fun migrationV10_outboxAuthorMismatchAbortsWithoutDeletingEitherRow() =
        assertV10MigrationRollback("outbox_author") { db ->
            db.query("SELECT payload_json FROM sync_outbox WHERE entity_id = '20'").use { cursor ->
                assertThat(cursor.moveToFirst()).isTrue()
                val payload = org.json.JSONObject(cursor.getString(0)).put("createdByName", "Wrong author")
                db.execSQL("UPDATE sync_outbox SET payload_json = ? WHERE entity_id = '20'", arrayOf(payload.toString()))
            }
        }

    private fun assertV10MigrationRollback(suffix: String, corrupt: (SupportSQLiteDatabase) -> Unit) {
        val context = RuntimeEnvironment.getApplication()
        val dbName = "migration_v10_conflict_$suffix.db"
        try {
            helper.createDatabase(dbName, 10).use { db ->
                seedV10DedupFixture(db)
                corrupt(db)
                db.beginTransaction()
                try {
                    assertFailsWith<IllegalStateException> {
                        NotePayDatabase.MIGRATION_10_11.migrate(db)
                    }
                } finally {
                    db.endTransaction()
                }
                db.query("SELECT id FROM transactions WHERE id IN (10, 11, 20, 21) ORDER BY id").use { cursor ->
                    assertThat(cursor.count).isEqualTo(4)
                }
                db.query("SELECT transaction_id FROM bill_splits WHERE id = 5").use { cursor ->
                    assertThat(cursor.moveToFirst()).isTrue()
                    assertThat(cursor.getLong(0)).isEqualTo(10L)
                }
                assertSqliteIntegrityAndForeignKeys(db, "conflicting duplicate rollback")
            }
        } finally {
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun migrationV10_failedRoomOpenPreservesDatabaseAndCanRetryAfterVerifiedRepair() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val dbName = "migration_v10_failed_open.db"
        val path = context.getDatabasePath(dbName).absolutePath
        try {
            helper.createDatabase(dbName, 10).use { db ->
                seedV10DedupFixture(db)
                // First duplicate pair is equivalent. Second pair conflicts after
                // the first pass has already updated a dependent bill split.
                db.execSQL("UPDATE transactions SET amount_cents = 23000 WHERE id = 20")
            }
            val original = readLegacySnapshot(path)
            repeat(2) {
                val room = openRoomDatabase(dbName)
                try {
                    // Force the real Room open/migration path, not a manually
                    // managed transaction around the Migration callback.
                    val failure = assertFailsWith<Exception> {
                        room.openHelper.writableDatabase
                    }
                    assertThat(generateSequence<Throwable>(failure) { it.cause }.any {
                        it.message == "Cannot safely deduplicate conflicting v10 transactions"
                    }).isTrue()
                } finally {
                    room.close()
                }
                assertThat(readLegacySnapshot(path)).isEqualTo(original)
            }

            // Test-only repair using the known fixture's authoritative original
            // amount. Production must not guess or edit a real financial record.
            SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.execSQL("UPDATE transactions SET amount_cents = 22000 WHERE id = 20")
            }
            openRoomDatabase(dbName).let { room ->
                try {
                    assertSqliteIntegrityAndForeignKeys(room.openHelper.writableDatabase, "verified repair -> v$TARGET_SCHEMA_VERSION")
                    assertV10DedupSnapshot(room)
                } finally {
                    room.close()
                }
            }
        } finally {
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun databaseReadinessSharesFailedOpenAndRequiresExplicitRetry() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val dbName = "migration_v10_readiness_retry.db"
        val path = context.getDatabasePath(dbName).absolutePath
        try {
            helper.createDatabase(dbName, 10).use { db ->
                seedV10DedupFixture(db)
                db.execSQL("UPDATE transactions SET amount_cents = 23000 WHERE id = 20")
            }
            val original = readLegacySnapshot(path)
            val room = openRoomDatabase(dbName)
            try {
                val readiness = DatabaseReadiness(room, kotlinx.coroutines.Dispatchers.IO)
                val one = async { readiness.ensureReady() }
                val two = async { readiness.ensureReady() }
                assertThat(one.await()).isFalse()
                assertThat(two.await()).isFalse()
                assertThat(readLegacySnapshot(path)).isEqualTo(original)

                // Explicitly restore the authoritative synthetic fixture only.
                SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                    db.execSQL("UPDATE transactions SET amount_cents = 22000 WHERE id = 20")
                }
                assertThat(readiness.ensureReady()).isFalse()
                assertThat(readiness.ensureReady(retry = true)).isTrue()
                assertThat(readiness.ensureReady()).isTrue()
                assertV10DedupSnapshot(room)
            } finally {
                room.close()
            }
        } finally {
            context.deleteDatabase(dbName)
        }
    }

    private fun readLegacySnapshot(path: String): List<List<String?>> =
        SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            assertThat(db.version).isEqualTo(10)
            buildList {
                // Snapshot every persisted domain row and index/DDL definition
                // using stable ordering, including fields with null values.
                val queries = listOf(
                    "SELECT * FROM wallets ORDER BY id",
                    "SELECT * FROM transactions ORDER BY id",
                    "SELECT * FROM bill_splits ORDER BY id",
                    "SELECT * FROM debts ORDER BY id",
                    "SELECT * FROM debt_payments ORDER BY id",
                    "SELECT * FROM subscriptions ORDER BY id",
                    "SELECT * FROM sync_outbox ORDER BY operation_id",
                    "SELECT type, name, sql FROM sqlite_master ORDER BY type, name",
                )
                for (query in queries) {
                    db.rawQuery(query, null).use { cursor ->
                        add(listOf(query))
                        while (cursor.moveToNext()) {
                            add(List(cursor.columnCount) { column ->
                                if (cursor.isNull(column)) null else cursor.getString(column)
                            })
                        }
                    }
                }
                db.rawQuery("PRAGMA integrity_check", null).use { cursor ->
                    assertThat(cursor.moveToFirst()).isTrue()
                    assertThat(cursor.getString(0)).isEqualTo("ok")
                }
                db.rawQuery("PRAGMA foreign_key_check", null).use { cursor ->
                    assertThat(cursor.count).isEqualTo(0)
                }
            }
        }

    @Test
    fun migrationV6ToV15_keepsOlderReleaseLinkedRowsAcrossNullSyncKeys() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val dbName = "migration_v6_linked_rows.db"
        try {
            helper.createDatabase(dbName, 6).use { db ->
                seedLegacyData(db, 6)
            }
            helper.runMigrationsAndValidate(
                dbName,
                TARGET_SCHEMA_VERSION,
                true,
                *ALL_MIGRATIONS.copyOfRange(5, ALL_MIGRATIONS.size),
            ).use { db ->
                assertSqliteIntegrityAndForeignKeys(db, "v6 linked -> v$TARGET_SCHEMA_VERSION")
                db.query("SELECT COUNT(*) FROM transactions WHERE remote_id IS NOT NULL OR operation_id IS NOT NULL").use { cursor ->
                    assertThat(cursor.moveToFirst()).isTrue()
                    assertThat(cursor.getInt(0)).isEqualTo(0)
                }
            }
            openRoomDatabase(dbName).let { db ->
                try {
                    assertMigratedSnapshot(db, 6)
                } finally {
                    db.close()
                }
            }
        } finally {
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun migrationFromV11ToV15_preservesFullDatasetAndHotQueryIndicesAcrossReopen() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val dbName = "migration_v11_to_15_indices_reopen.db"
        try {
            helper.createDatabase(dbName, 11).use { db ->
                seedLegacyData(db, 11)
            }

            helper.runMigrationsAndValidate(
                dbName,
                TARGET_SCHEMA_VERSION,
                true,
                NotePayDatabase.MIGRATION_11_12,
                NotePayDatabase.MIGRATION_12_13,
                NotePayDatabase.MIGRATION_13_14,
                NotePayDatabase.MIGRATION_14_15,
            ).use { migratedDb ->
                assertSqliteIntegrityAndForeignKeys(migratedDb, "v11 -> v$TARGET_SCHEMA_VERSION")
                assertHotQueryIndices(migratedDb)
            }

            openRoomDatabase(dbName).let { firstOpen ->
                try {
                    assertMigratedSnapshot(firstOpen, 11)
                } finally {
                    firstOpen.close()
                }
            }

            openRoomDatabase(dbName).let { reopened ->
                try {
                    assertMigratedSnapshot(reopened, 11)
                } finally {
                    reopened.close()
                }
            }
        } finally {
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun freshV15Database_foreignKeysAndReopenPersistAllEntities() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val dbName = "fresh_v15_reopen.db"
        try {
            openRoomDatabase(dbName).let { db ->
                try {
                    seedFreshV15Core(db)
                    seedFreshV15Dependents(db)
                    assertSqliteIntegrityAndForeignKeys(db.openHelper.writableDatabase, "fresh v$TARGET_SCHEMA_VERSION")
                } finally {
                    db.close()
                }
            }

            openRoomDatabase(dbName).let { reopened ->
                try {
                    assertFreshV15Entities(reopened)
                    assertSqliteIntegrityAndForeignKeys(reopened.openHelper.writableDatabase, "reopened v$TARGET_SCHEMA_VERSION")
                } finally {
                    reopened.close()
                }
            }
        } finally {
            context.deleteDatabase(dbName)
        }
    }

    private fun openRoomDatabase(dbName: String): NotePayDatabase =
        Room.databaseBuilder(
            RuntimeEnvironment.getApplication(),
            NotePayDatabase::class.java,
            dbName,
        )
            .addMigrations(*ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

    private fun seedLegacyData(db: SupportSQLiteDatabase, version: Int) {
        insertWalletFixture(db, version, WALLET_PRIMARY_ID, "Synthetic Cash", 1_000_000L, "cash", "primary", true, 1_000L)
        insertWalletFixture(db, version, WALLET_SECONDARY_ID, "Synthetic Bank", 2_500_000L, "bank", "secondary", false, 1_100L)

        insertTransactionFixture(
            db,
            version,
            TxFixture(
                id = TX_SALARY_ID,
                amountCents = 500_000L,
                type = "INCOME",
                category = "SALARY",
                note = "Synthetic salary",
                occurredAt = 10_000L,
                walletId = WALLET_PRIMARY_ID,
                remoteId = "rem-tx-10",
                operationId = "op-tx-10",
                syncStatus = "SYNCED",
            ),
        )
        insertTransactionFixture(
            db,
            version,
            TxFixture(
                id = TX_LUNCH_ID,
                amountCents = 200_000L,
                type = "EXPENSE",
                category = "FOOD",
                note = "Synthetic lunch",
                occurredAt = 10_500L,
                walletId = WALLET_PRIMARY_ID,
                isAutoCapture = true,
            ),
        )

        if (version >= 3) seedBillSplits(db)
        if (version >= 4) seedSubscriptions(db)
        if (version >= 5) seedTransferPair(db, version)
        if (version >= 6) seedDebtsAndPayments(db)
        if (version >= 10) seedSoftDeletedAndOutbox(db, version)
        if (version >= 14) {
            db.execSQL(
                "INSERT INTO bill_split_create_receipts (request_id, transaction_id, payload_hash) VALUES (?, ?, ?)",
                arrayOf(
                    legacyBillSplitReceipt.requestId,
                    legacyBillSplitReceipt.transactionId,
                    legacyBillSplitReceipt.payloadHash,
                ),
            )
        }
    }

    private fun insertWalletFixture(
        db: SupportSQLiteDatabase,
        version: Int,
        id: Long,
        name: String,
        initialBalanceCents: Long,
        iconKey: String,
        colorKey: String,
        isActive: Boolean,
        createdAt: Long,
    ) {
        val values = ContentValues().apply {
            put("id", id)
            put("name", name)
            put("initial_balance_cents", initialBalanceCents)
            put("icon_key", iconKey)
            put("color_key", colorKey)
            put("is_active", if (isActive) 1 else 0)
            put("created_at", createdAt)
            if (version >= 2) {
                if (id == WALLET_PRIMARY_ID) put("budget_limit_cents", 500_000L) else putNull("budget_limit_cents")
            }
            if (version >= 3 && id == WALLET_SECONDARY_ID) {
                put("linked_package_name", "com.example.bank")
                put("bank_bin", "970400")
                put("account_number", "SYNTHETIC-ACCOUNT-ID")
                put("account_name", "SYNTH A")
            }
            if (version >= 8) {
                put("wallet_type", if (id == WALLET_PRIMARY_ID) "CASH" else "BANK")
                put("account_nature", "ASSET")
                put("currency_code", if (id == WALLET_PRIMARY_ID) "VND" else "USD")
                putNull("credit_limit_cents")
                put("is_archived", 0)
            }
            if (version >= 9) {
                put("purpose", if (id == WALLET_PRIMARY_ID) "PERSONAL" else "SAVINGS")
                if (id == WALLET_SECONDARY_ID) {
                    put("target_amount_cents", 5_000_000L)
                    put("target_date_epoch_day", 22_000L)
                }
                put("include_in_total_balance", 1)
            }
            if (version >= 10) {
                if (id == WALLET_PRIMARY_ID) {
                    putNull("remote_id")
                    put("is_shared", 0)
                    put("sync_status", "LOCAL_ONLY")
                    putNull("shared_role")
                    put("updated_at_epoch_ms", 1_200L)
                } else {
                    put("remote_id", REMOTE_WALLET_ID)
                    put("is_shared", 1)
                    put("sync_status", "SYNCED")
                    put("shared_role", "OWNER")
                    put("updated_at_epoch_ms", 1_500L)
                }
            }
        }
        db.insert("wallets", SQLiteDatabase.CONFLICT_ABORT, values)
    }

    private fun insertTransactionFixture(
        db: SupportSQLiteDatabase,
        version: Int,
        tx: TxFixture,
    ) {
        val values = ContentValues().apply {
            put("id", tx.id)
            put("amount_cents", tx.amountCents)
            put("type", tx.type)
            put("category", tx.category)
            put("note", tx.note)
            put("occurred_at", tx.occurredAt)
            put("wallet_id", tx.walletId)
            put("created_at", tx.occurredAt)
            if (version >= 4) put("is_auto_capture", if (tx.isAutoCapture) 1 else 0)
            if (version >= 5) put("is_internal_transfer", if (tx.isInternalTransfer) 1 else 0)
            if (version >= 7) {
                if (tx.transferGroupId != null) put("transfer_group_id", tx.transferGroupId) else putNull("transfer_group_id")
            }
            if (version >= 10) {
                if (tx.remoteId != null) put("remote_id", tx.remoteId) else putNull("remote_id")
                if (tx.operationId != null) put("operation_id", tx.operationId) else putNull("operation_id")
                put("sync_status", tx.syncStatus)
                if (tx.remoteId != null) {
                    put("created_by_user_id", "uid-synthetic-a")
                    put("created_by_name", "Synthetic User A")
                }
                put("updated_at_epoch_ms", tx.deletedAt ?: tx.occurredAt)
                if (tx.deletedAt != null) put("deleted_at_epoch_ms", tx.deletedAt) else putNull("deleted_at_epoch_ms")
            }
        }
        db.insert("transactions", SQLiteDatabase.CONFLICT_ABORT, values)
    }

    private fun seedBillSplits(db: SupportSQLiteDatabase) {
        db.insert(
            "bill_splits",
            SQLiteDatabase.CONFLICT_ABORT,
            ContentValues().apply {
                put("id", 1L)
                put("transaction_id", TX_LUNCH_ID)
                put("debtor_name", "Synthetic User A")
                put("amount_cents", 100_000L)
                put("is_paid", 0)
                put("memo_code", "SYNTH11A")
                putNull("paid_at")
                put("created_at", 10_600L)
            },
        )
        db.insert(
            "bill_splits",
            SQLiteDatabase.CONFLICT_ABORT,
            ContentValues().apply {
                put("id", 2L)
                put("transaction_id", TX_LUNCH_ID)
                put("debtor_name", "Synthetic User B")
                put("amount_cents", 50_000L)
                put("is_paid", 1)
                put("memo_code", "SYNTH11B")
                put("paid_at", 10_700L)
                put("created_at", 10_600L)
            },
        )
    }

    private fun seedSubscriptions(db: SupportSQLiteDatabase) {
        db.insert(
            "subscriptions",
            SQLiteDatabase.CONFLICT_ABORT,
            ContentValues().apply {
                put("id", 1L)
                put("name", "Synthetic Stream")
                put("amount_cents", 59_000L)
                put("category", "ENTERTAINMENT")
                put("next_due_date", 30_000L)
                put("repeat_months", 1)
                put("remind_days_before", 3)
                put("note", "monthly")
                put("is_active", 1)
                put("created_at", 10_000L)
            },
        )
        db.insert(
            "subscriptions",
            SQLiteDatabase.CONFLICT_ABORT,
            ContentValues().apply {
                put("id", 2L)
                put("name", "Synthetic Cloud")
                put("amount_cents", 19_000L)
                put("category", "UTILITIES")
                put("next_due_date", 40_000L)
                put("repeat_months", 12)
                put("remind_days_before", 7)
                put("note", "paused")
                put("is_active", 0)
                put("created_at", 10_100L)
            },
        )
    }

    private fun seedTransferPair(db: SupportSQLiteDatabase, version: Int) {
        insertTransactionFixture(
            db,
            version,
            TxFixture(
                id = TX_TRANSFER_OUT_ID,
                amountCents = 300_000L,
                type = "EXPENSE",
                category = "OTHER",
                note = "Synthetic transfer out",
                occurredAt = 11_000L,
                walletId = WALLET_PRIMARY_ID,
                isInternalTransfer = true,
                transferGroupId = TRANSFER_GROUP_ID,
                remoteId = "rem-tx-12",
                operationId = "op-tx-12",
                syncStatus = "PENDING",
            ),
        )
        insertTransactionFixture(
            db,
            version,
            TxFixture(
                id = TX_TRANSFER_IN_ID,
                amountCents = 300_000L,
                type = "INCOME",
                category = "OTHER",
                note = "Synthetic transfer in",
                occurredAt = 11_000L,
                walletId = WALLET_SECONDARY_ID,
                isInternalTransfer = true,
                transferGroupId = TRANSFER_GROUP_ID,
                remoteId = "rem-tx-13",
                operationId = "op-tx-13",
                syncStatus = "SYNCED",
            ),
        )
    }

    private fun seedDebtsAndPayments(db: SupportSQLiteDatabase) {
        db.insert(
            "debts",
            SQLiteDatabase.CONFLICT_ABORT,
            ContentValues().apply {
                put("id", 1L)
                put("person_name", "Synthetic User A")
                putNull("phone_number")
                put("type", "LEND")
                put("original_amount_cents", 400_000L)
                put("wallet_id", WALLET_PRIMARY_ID)
                put("created_at", 10_200L)
                put("due_date", 50_000L)
                put("note", "synthetic lend")
                put("is_settled", 0)
            },
        )
        db.insert(
            "debts",
            SQLiteDatabase.CONFLICT_ABORT,
            ContentValues().apply {
                put("id", 2L)
                put("person_name", "Synthetic User B")
                putNull("phone_number")
                put("type", "BORROW")
                put("original_amount_cents", 150_000L)
                put("wallet_id", WALLET_SECONDARY_ID)
                put("created_at", 10_300L)
                put("due_date", 60_000L)
                put("note", "synthetic borrow")
                put("is_settled", 1)
            },
        )
        db.insert(
            "debt_payments",
            SQLiteDatabase.CONFLICT_ABORT,
            ContentValues().apply {
                put("id", 1L)
                put("debt_id", 1L)
                put("amount_cents", 150_000L)
                put("wallet_id", WALLET_PRIMARY_ID)
                put("paid_at", 10_800L)
                put("note", "partial")
                put("transaction_id", TX_SALARY_ID)
            },
        )
        db.insert(
            "debt_payments",
            SQLiteDatabase.CONFLICT_ABORT,
            ContentValues().apply {
                put("id", 2L)
                put("debt_id", 2L)
                put("amount_cents", 150_000L)
                put("wallet_id", WALLET_SECONDARY_ID)
                put("paid_at", 10_900L)
                put("note", "settled")
                putNull("transaction_id")
            },
        )
    }

    private fun seedSoftDeletedAndOutbox(db: SupportSQLiteDatabase, version: Int) {
        insertTransactionFixture(
            db,
            version,
            TxFixture(
                id = TX_SOFT_DELETED_ID,
                amountCents = 75_000L,
                type = "EXPENSE",
                category = "FOOD",
                note = "Synthetic deleted",
                occurredAt = 11_500L,
                walletId = WALLET_PRIMARY_ID,
                remoteId = "rem-tx-14",
                operationId = "op-tx-14",
                syncStatus = "PENDING",
                deletedAt = 12_000L,
            ),
        )
        insertOutboxRow(db, "op-outbox-pending", "12", SyncOutboxEntity.ACTION_UPSERT, SyncOutboxEntity.STATUS_PENDING, 0, null, 11_000L)
        insertOutboxRow(
            db,
            "op-outbox-failed",
            "14",
            SyncOutboxEntity.ACTION_DELETE,
            SyncOutboxEntity.STATUS_FAILED,
            2,
            "simulated network timeout",
            12_000L,
        )
        insertOutboxRow(db, "op-outbox-synced", "13", SyncOutboxEntity.ACTION_UPSERT, SyncOutboxEntity.STATUS_SYNCED, 0, null, 11_200L)
    }

    private fun insertOutboxRow(
        db: SupportSQLiteDatabase,
        operationId: String,
        entityId: String,
        action: String,
        status: String,
        retryCount: Int,
        lastError: String?,
        timestamp: Long,
    ) {
        db.insert(
            "sync_outbox",
            SQLiteDatabase.CONFLICT_ABORT,
            ContentValues().apply {
                put("operation_id", operationId)
                put("entity_type", SyncOutboxEntity.ENTITY_TYPE_TRANSACTION)
                put("entity_id", entityId)
                put("wallet_remote_id", REMOTE_WALLET_ID)
                put("action", action)
                put("payload_json", "{}")
                put("status", status)
                put("retry_count", retryCount)
                if (lastError != null) put("last_error", lastError) else putNull("last_error")
                put("created_at_epoch_ms", timestamp)
                put("updated_at_epoch_ms", timestamp)
            },
        )
    }

    private suspend fun assertMigratedSnapshot(db: NotePayDatabase, fromVersion: Int) {
        val label = "v$fromVersion -> v$TARGET_SCHEMA_VERSION"
        assertWalletsAfterMigration(db, fromVersion, label)
        assertTransactionsAndBalancesAfterMigration(db, fromVersion, label)
        assertOptionalTablesAfterMigration(db, fromVersion, label)
        val sqlite = db.openHelper.writableDatabase
        sqlite.query("SELECT COUNT(*) FROM bill_split_create_receipts").use { cursor ->
            assertThat(cursor.moveToFirst()).isTrue()
            assertThat(cursor.getInt(0)).isEqualTo(if (fromVersion >= 14) 1 else 0)
        }
        if (fromVersion >= 14) {
            assertThat(db.billSplitDao().getCreateReceipt(legacyBillSplitReceipt.requestId)).isEqualTo(legacyBillSplitReceipt)
        }
        sqlite.query("SELECT COUNT(*) FROM debt_create_receipts").use { cursor ->
            assertThat(cursor.moveToFirst()).isTrue()
            assertThat(cursor.getInt(0)).isEqualTo(0)
        }
    }

    private suspend fun assertWalletsAfterMigration(db: NotePayDatabase, fromVersion: Int, label: String) {
        val wallets = db.walletDao().getAll().associateBy { it.id }
        assertThat(wallets.size).isEqualTo(2)

        val primary = wallets.getValue(WALLET_PRIMARY_ID)
        assertThat(primary.name).isEqualTo("Synthetic Cash")
        assertThat(primary.initialBalanceCents).isEqualTo(1_000_000L)
        assertThat(primary.isActive).isTrue()
        assertThat(primary.budgetLimitCents).isEqualTo(if (fromVersion >= 2) 500_000L else null)
        assertThat(primary.currencyCode).isEqualTo("VND")
        assertThat(primary.purpose).isEqualTo("PERSONAL")
        assertThat(primary.includeInTotalBalance).isTrue()
        assertThat(primary.isShared).isFalse()
        assertThat(primary.syncStatus).isEqualTo("LOCAL_ONLY")

        val secondary = wallets.getValue(WALLET_SECONDARY_ID)
        assertThat(secondary.name).isEqualTo("Synthetic Bank")
        assertThat(secondary.initialBalanceCents).isEqualTo(2_500_000L)
        assertThat(secondary.accountNumber).isEqualTo(if (fromVersion >= 3) "SYNTHETIC-ACCOUNT-ID" else null)
        assertThat(secondary.currencyCode).isEqualTo(if (fromVersion >= 8) "USD" else "VND")
        assertThat(secondary.purpose).isEqualTo(if (fromVersion >= 9) "SAVINGS" else "PERSONAL")
        assertThat(secondary.targetAmountCents).isEqualTo(if (fromVersion >= 9) 5_000_000L else null)
        assertThat(secondary.isShared).isEqualTo(fromVersion >= 10)
        assertThat(secondary.syncStatus).isEqualTo(if (fromVersion >= 10) "SYNCED" else "LOCAL_ONLY")
        assertThat(secondary.remoteId).isEqualTo(if (fromVersion >= 10) REMOTE_WALLET_ID else null)
        check(primary.id != secondary.id) { "Distinct wallet IDs expected for $label" }
    }

    private suspend fun assertTransactionsAndBalancesAfterMigration(
        db: NotePayDatabase,
        fromVersion: Int,
        label: String,
    ) {
        val activeTxs = db.transactionDao().getAll().associateBy { it.id }
        val expectedTxCount = if (fromVersion >= 5) 4 else 2
        assertThat(activeTxs.size).isEqualTo(expectedTxCount)
        assertThat(activeTxs.getValue(TX_LUNCH_ID).isAutoCapture).isEqualTo(fromVersion >= 4)

        val stats = db.transactionDao().observeWalletStats(0L, 20_000L).first().associateBy { it.walletId }
        val primaryStats = stats.getValue(WALLET_PRIMARY_ID)
        if (fromVersion >= 5) {
            assertThat(primaryStats.allTimeIncomeCents).isEqualTo(500_000L)
            assertThat(primaryStats.allTimeExpenseCents).isEqualTo(500_000L)
            assertThat(primaryStats.monthIncomeCents).isEqualTo(500_000L)
            assertThat(primaryStats.monthExpenseCents).isEqualTo(200_000L)
            assertThat(primaryStats.txCount).isEqualTo(3)
            val secondaryStats = stats.getValue(WALLET_SECONDARY_ID)
            assertThat(secondaryStats.allTimeIncomeCents).isEqualTo(300_000L)
            assertThat(secondaryStats.allTimeExpenseCents).isEqualTo(0L)
            assertThat(secondaryStats.monthIncomeCents).isEqualTo(0L)
            assertThat(secondaryStats.txCount).isEqualTo(1)
            assertThat(activeTxs.getValue(TX_TRANSFER_OUT_ID).isInternalTransfer).isTrue()
            assertThat(activeTxs.getValue(TX_TRANSFER_IN_ID).isInternalTransfer).isTrue()
            if (fromVersion >= 7) {
                val legs = db.transactionDao().getByTransferGroupId(TRANSFER_GROUP_ID)
                assertThat(legs.map { it.id }).containsExactly(TX_TRANSFER_OUT_ID, TX_TRANSFER_IN_ID)
            }
        } else {
            assertThat(primaryStats.allTimeIncomeCents).isEqualTo(500_000L)
            assertThat(primaryStats.allTimeExpenseCents).isEqualTo(200_000L)
            assertThat(primaryStats.txCount).isEqualTo(2)
            assertThat(stats.containsKey(WALLET_SECONDARY_ID)).isFalse()
        }
        check(activeTxs.containsKey(TX_SALARY_ID)) { "Salary tx missing for $label" }
    }

    private suspend fun assertOptionalTablesAfterMigration(
        db: NotePayDatabase,
        fromVersion: Int,
        label: String,
    ) {
        if (fromVersion >= 3) {
            val splits = db.billSplitDao().getAll().associateBy { it.id }
            assertThat(splits.size).isEqualTo(2)
            assertThat(splits.getValue(1L).isPaid).isFalse()
            assertThat(splits.getValue(1L).transactionId).isEqualTo(TX_LUNCH_ID)
            assertThat(splits.getValue(2L).isPaid).isTrue()
            assertThat(splits.getValue(2L).paidAt).isEqualTo(10_700L)
            assertThat(splits.values.all { it.reconciliationTxId == null }).isTrue()
        } else {
            assertThat(db.billSplitDao().getAll()).isEmpty()
        }

        if (fromVersion >= 4) {
            val subs = db.subscriptionDao().getAll().associateBy { it.id }
            assertThat(subs.size).isEqualTo(2)
            assertThat(subs.getValue(1L).isActive).isTrue()
            assertThat(subs.getValue(2L).isActive).isFalse()
        } else {
            assertThat(db.subscriptionDao().getAll()).isEmpty()
        }

        if (fromVersion >= 6) {
            val debts = db.debtDao().getAllDebts().associateBy { it.id }
            val payments = db.debtDao().getAllPayments().associateBy { it.id }
            assertThat(debts.size).isEqualTo(2)
            assertThat(debts.getValue(1L).isSettled).isFalse()
            assertThat(debts.getValue(1L).walletId).isEqualTo(WALLET_PRIMARY_ID)
            assertThat(debts.getValue(2L).isSettled).isTrue()
            assertThat(payments.size).isEqualTo(2)
            assertThat(payments.getValue(1L).transactionId).isEqualTo(TX_SALARY_ID)
            assertThat(payments.getValue(2L).transactionId).isNull()
        } else {
            assertThat(db.debtDao().getAllDebts()).isEmpty()
            assertThat(db.debtDao().getAllPayments()).isEmpty()
        }

        if (fromVersion >= 10) {
            val softDeleted = db.transactionDao().getById(TX_SOFT_DELETED_ID)
            assertThat(softDeleted?.deletedAtEpochMs).isEqualTo(12_000L)
            assertThat(db.transactionDao().getAll().none { it.id == TX_SOFT_DELETED_ID }).isTrue()

            val outbox = db.syncOutboxDao().getAll().associateBy { it.operationId }
            assertThat(outbox.size).isEqualTo(3)
            assertThat(outbox.getValue("op-outbox-pending").status).isEqualTo(SyncOutboxEntity.STATUS_PENDING)
            assertThat(outbox.getValue("op-outbox-failed").retryCount).isEqualTo(2)
            assertThat(outbox.getValue("op-outbox-failed").lastError).isEqualTo("simulated network timeout")
            assertThat(outbox.getValue("op-outbox-synced").status).isEqualTo(SyncOutboxEntity.STATUS_SYNCED)
            assertThat(db.syncOutboxDao().getRetryable(maxRetries = 5)).hasSize(2)
        } else {
            assertThat(db.syncOutboxDao().getAll()).isEmpty()
        }
        check(label.isNotBlank())
    }

    private fun seedV10DedupFixture(db: SupportSQLiteDatabase) {
        insertWalletFixture(db, 10, WALLET_PRIMARY_ID, "Synthetic Cash", 500_000L, "cash", "primary", true, 1_000L)
        insertWalletFixture(db, 10, WALLET_SECONDARY_ID, "Synthetic Shared", 1_000_000L, "bank", "secondary", false, 1_100L)

        listOf(
            TxFixture(10L, 12_000L, "EXPENSE", "FOOD", "New dup remote", 1_100L, 1L, remoteId = "dup-rem", operationId = "op-11", syncStatus = "SYNCED"),
            TxFixture(11L, 12_000L, "EXPENSE", "FOOD", "New dup remote", 1_100L, 1L, remoteId = "dup-rem", operationId = "op-11", syncStatus = "SYNCED"),
            TxFixture(20L, 22_000L, "EXPENSE", "FOOD", "New dup op", 2_100L, WALLET_SECONDARY_ID, operationId = "dup-op", syncStatus = "PENDING"),
            TxFixture(21L, 22_000L, "EXPENSE", "FOOD", "New dup op", 2_100L, WALLET_SECONDARY_ID, operationId = "dup-op", syncStatus = "PENDING"),
            TxFixture(30L, 30_000L, "EXPENSE", "FOOD", "Local 1", 3_000L, 1L),
            TxFixture(31L, 31_000L, "EXPENSE", "FOOD", "Local 2", 3_100L, 1L),
            TxFixture(40L, 40_000L, "EXPENSE", "FOOD", "Soft deleted", 4_000L, 2L, remoteId = "rem-40", operationId = "op-40", syncStatus = "PENDING", deletedAt = 4_500L),
        ).forEach { tx -> insertTransactionFixture(db, 10, tx) }

        db.insert(
            "bill_splits",
            SQLiteDatabase.CONFLICT_ABORT,
            ContentValues().apply {
                put("id", 5L)
                put("transaction_id", 10L)
                put("debtor_name", "Synthetic User A")
                put("amount_cents", 6_000L)
                put("is_paid", 0)
                put("memo_code", "SYNTH-DEDUP")
                put("created_at", 1_200L)
            },
        )
        db.execSQL(
            "INSERT INTO debts (id, person_name, type, original_amount_cents, created_at, note, is_settled) VALUES (5, 'Synthetic debt', 'BORROW', 22000, 1000, '', 0)",
        )
        db.execSQL(
            "INSERT INTO debt_payments (id, debt_id, amount_cents, wallet_id, paid_at, note, transaction_id) VALUES (5, 5, 22000, 2, 2100, '', 20)",
        )
        insertOutboxRow(db, "dup-op", "20", SyncOutboxEntity.ACTION_UPSERT, SyncOutboxEntity.STATUS_PENDING, 1, "retrying", 2_200L)
        val payload = org.json.JSONObject()
            .put("localTransactionId", 20L)
            .put("operationId", "dup-op")
            .put("walletRemoteId", REMOTE_WALLET_ID)
            .put("type", "EXPENSE")
            .put("amountMinor", 22_000L)
            .put("categoryId", "FOOD")
            .put("note", "New dup op")
            .put("occurredAtEpochMs", 2_100L)
            .put("updatedAtEpochMs", 2_100L)
        db.execSQL("UPDATE sync_outbox SET payload_json = ? WHERE operation_id = 'dup-op'", arrayOf(payload.toString()))
    }

    private suspend fun assertV10DedupSnapshot(db: NotePayDatabase) {
        val activeIds = db.transactionDao().getAll().map { it.id }
        assertThat(activeIds).containsExactly(11L, 21L, 30L, 31L)
        assertThat(db.transactionDao().getById(10L)).isNull()
        assertThat(db.transactionDao().getById(20L)).isNull()
        assertThat(db.transactionDao().getById(40L)?.deletedAtEpochMs).isEqualTo(4_500L)
        assertThat(db.billSplitDao().getByMemoCode("SYNTH-DEDUP")?.transactionId).isEqualTo(11L)
        assertThat(db.debtDao().getAllPayments().single().transactionId).isEqualTo(21L)
        val outbox = checkNotNull(db.syncOutboxDao().getByOperationId("dup-op"))
        assertThat(outbox.entityId).isEqualTo("21")
        val payload = org.json.JSONObject(outbox.payloadJson)
        assertThat(payload.getLong("localTransactionId")).isEqualTo(21L)
        assertThat(payload.getString("operationId")).isEqualTo("dup-op")
        assertThat(payload.getLong("amountMinor")).isEqualTo(22_000L)
        assertThat(payload.getLong("updatedAtEpochMs")).isEqualTo(2_100L)
        assertThat(outbox.status).isEqualTo(SyncOutboxEntity.STATUS_PENDING)
        assertThat(outbox.retryCount).isEqualTo(1)
        assertThat(outbox.lastError).isEqualTo("retrying")
    }

    private fun assertUniqueSyncKeyConstraints(db: SupportSQLiteDatabase) {
        assertFailsWith<SQLiteConstraintException> {
            db.execSQL(
                """
                INSERT INTO transactions (amount_cents, type, category, note, occurred_at, wallet_id, created_at, remote_id, operation_id)
                VALUES (1000, 'EXPENSE', 'FOOD', 'Dup remote', 5000, 1, 5000, 'dup-rem', 'op-unique-a')
                """.trimIndent(),
            )
        }
        assertFailsWith<SQLiteConstraintException> {
            db.execSQL(
                """
                INSERT INTO transactions (amount_cents, type, category, note, occurred_at, wallet_id, created_at, remote_id, operation_id)
                VALUES (1000, 'EXPENSE', 'FOOD', 'Dup op', 5100, 1, 5100, 'rem-unique-a', 'dup-op')
                """.trimIndent(),
            )
        }
    }

    private suspend fun seedFreshV15Core(db: NotePayDatabase) {
        db.walletDao().upsert(
            WalletEntity(
                id = WALLET_PRIMARY_ID,
                name = "Synthetic Cash",
                initialBalanceCents = 1_000_000L,
                iconKey = "cash",
                colorKey = "primary",
                isActive = true,
                createdAt = 1_000L,
            ),
        )
        db.walletDao().upsert(
            WalletEntity(
                id = WALLET_SECONDARY_ID,
                name = "Synthetic Goal",
                initialBalanceCents = 500_000L,
                iconKey = "savings",
                colorKey = "ocean",
                isActive = false,
                createdAt = 1_100L,
                purpose = "SAVINGS",
                targetAmountCents = 2_000_000L,
                remoteId = REMOTE_WALLET_ID,
                isShared = true,
                syncStatus = "SYNCED",
                sharedRole = "OWNER",
            ),
        )
        db.transactionDao().upsert(
            TransactionEntity(
                id = 100L,
                amountCents = 250_000L,
                type = "EXPENSE",
                category = "OTHER",
                note = "Transfer out",
                occurredAt = 2_000L,
                walletId = WALLET_PRIMARY_ID,
                createdAt = 2_000L,
                isInternalTransfer = true,
                transferGroupId = TRANSFER_GROUP_ID,
            ),
        )
        db.transactionDao().upsert(
            TransactionEntity(
                id = 101L,
                amountCents = 250_000L,
                type = "INCOME",
                category = "OTHER",
                note = "Transfer in",
                occurredAt = 2_000L,
                walletId = WALLET_SECONDARY_ID,
                createdAt = 2_000L,
                isInternalTransfer = true,
                transferGroupId = TRANSFER_GROUP_ID,
            ),
        )
    }

    private suspend fun seedFreshV15Dependents(db: NotePayDatabase) {
        db.billSplitDao().upsert(
            BillSplitEntity(
                id = 10L,
                transactionId = 100L,
                debtorName = "Synthetic User A",
                amountCents = 50_000L,
                memoCode = "SYNTH-V12",
                createdAt = 2_100L,
            ),
        )
        db.billSplitDao().insertCreateReceipt(
            BillSplitCreateReceiptEntity("synthetic-v14-request", 100L, "synthetic-hash"),
        )
        db.subscriptionDao().upsert(
            SubscriptionEntity(
                id = 20L,
                name = "Synthetic Plan",
                amountCents = 99_000L,
                category = "UTILITIES",
                nextDueDate = 9_000L,
                repeatMonths = 1,
                remindDaysBefore = 3,
                createdAt = 2_200L,
            ),
        )
        db.debtDao().insertDebt(
            DebtEntity(
                id = 30L,
                personName = "Synthetic User B",
                type = "LEND",
                originalAmountCents = 300_000L,
                walletId = WALLET_PRIMARY_ID,
                createdAt = 2_300L,
            ),
        )
        db.debtDao().insertPayment(
            DebtPaymentEntity(
                id = 40L,
                debtId = 30L,
                amountCents = 100_000L,
                walletId = WALLET_PRIMARY_ID,
                paidAt = 2_400L,
                transactionId = 100L,
            ),
        )
        db.debtDao().insertCreateReceipt(freshDebtReceipt)
        db.syncOutboxDao().upsert(
            SyncOutboxEntity(
                operationId = "op-v12",
                entityType = SyncOutboxEntity.ENTITY_TYPE_TRANSACTION,
                entityId = "101",
                walletRemoteId = REMOTE_WALLET_ID,
                action = SyncOutboxEntity.ACTION_UPSERT,
                payloadJson = "{}",
                createdAtEpochMs = 2_500L,
                updatedAtEpochMs = 2_500L,
            ),
        )
    }

    private data class TxFixture(
        val id: Long,
        val amountCents: Long,
        val type: String,
        val category: String,
        val note: String,
        val occurredAt: Long,
        val walletId: Long,
        val isAutoCapture: Boolean = false,
        val isInternalTransfer: Boolean = false,
        val transferGroupId: String? = null,
        val remoteId: String? = null,
        val operationId: String? = null,
        val syncStatus: String = "LOCAL_ONLY",
        val deletedAt: Long? = null,
    )

    private suspend fun assertFreshV15Entities(db: NotePayDatabase) {
        assertThat(db.walletDao().getAll()).hasSize(2)
        assertThat(db.transactionDao().getByTransferGroupId(TRANSFER_GROUP_ID)).hasSize(2)
        assertThat(db.billSplitDao().getByMemoCode("SYNTH-V12")?.transactionId).isEqualTo(100L)
        assertThat(db.billSplitDao().getCreateReceipt("synthetic-v14-request"))
            .isEqualTo(BillSplitCreateReceiptEntity("synthetic-v14-request", 100L, "synthetic-hash"))
        assertThat(db.subscriptionDao().getAll()).hasSize(1)
        assertThat(db.debtDao().getAllDebts()).hasSize(1)
        assertThat(db.debtDao().getAllPayments().single().transactionId).isEqualTo(100L)
        assertThat(db.debtDao().getCreateReceipt(freshDebtReceipt.draftId)).isEqualTo(freshDebtReceipt)
        assertThat(db.syncOutboxDao().getByOperationId("op-v12")?.status).isEqualTo(SyncOutboxEntity.STATUS_PENDING)
    }

    private fun assertSqliteIntegrityAndForeignKeys(db: SupportSQLiteDatabase, contextLabel: String) {
        db.execSQL("PRAGMA foreign_keys = ON")
        db.query("PRAGMA integrity_check").use { cursor ->
            assertThat(cursor.moveToFirst()).isTrue()
            assertThat(cursor.getString(0)).isEqualTo("ok")
        }
        db.query("PRAGMA foreign_key_check").use { cursor ->
            check(!cursor.moveToFirst()) { "Foreign key violation detected after $contextLabel" }
        }
    }

    private fun assertHotQueryIndices(db: SupportSQLiteDatabase) {
        val indexNames = mutableSetOf<String>()
        db.query("SELECT name FROM sqlite_master WHERE type = 'index'").use { cursor ->
            while (cursor.moveToNext()) {
                indexNames.add(cursor.getString(0))
            }
        }
        assertThat(indexNames).containsAtLeast(
            "index_transactions_transfer_group_id",
            "index_transactions_wallet_id_deleted_at_epoch_ms_occurred_at",
            "index_transactions_deleted_at_epoch_ms_occurred_at",
            "index_bill_splits_is_paid",
            "index_bill_splits_memo_code",
            "index_subscriptions_is_active_next_due_date",
            "index_wallets_is_shared",
            "index_debt_payments_wallet_id",
            "index_bill_splits_reconciliation_tx_id",
            "index_bill_split_create_receipts_transaction_id",
            "index_debt_create_receipts_debt_id",
        )
    }

    private companion object {
        const val TARGET_SCHEMA_VERSION = 15
        const val WALLET_PRIMARY_ID = 1L
        const val WALLET_SECONDARY_ID = 2L
        const val TX_SALARY_ID = 10L
        const val TX_LUNCH_ID = 11L
        const val TX_TRANSFER_OUT_ID = 12L
        const val TX_TRANSFER_IN_ID = 13L
        const val TX_SOFT_DELETED_ID = 14L
        const val TRANSFER_GROUP_ID = "grp-mig-1"
        const val REMOTE_WALLET_ID = "rem-wallet-2"
        val legacyBillSplitReceipt = BillSplitCreateReceiptEntity("synthetic-v14-request", TX_LUNCH_ID, "synthetic-hash")
        val freshDebtReceipt = DebtCreateReceiptEntity("synthetic-v15-draft", 30L, "synthetic-debt-hash")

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
     * Workaround for androidx.sqlite path comparison on Windows Robolectric runners.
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
