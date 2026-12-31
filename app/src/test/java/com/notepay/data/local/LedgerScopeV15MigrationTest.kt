package com.notepay.data.local

import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import com.notepay.data.local.entity.SharedSyncCursorEntity
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertFailsWith

/**
 * Staged schema assurance, not end-to-end actor/restore acceptance.
 * Requires KSP-generated 15.json before execution. No production data.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LedgerScopeV15MigrationTest {
    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        NotePayDatabase::class.java,
        emptyList(),
        WindowsPathCompatibleOpenHelperFactory(),
    )

    @Test
    fun legacyGraphQuarantineRetainsEveryOriginalFieldAndVerifiedLocalComponentsAcrossReopen() = runTest {
        val name = "v15_legacy_graph.db"
        val context = RuntimeEnvironment.getApplication()
        try {
            val before = helper.createDatabase(name, 14).use { db ->
                seedGraph(db)
                snapshotOriginal(db)
            }
            helper.runMigrationsAndValidate(name, 15, true, NotePayDatabase.MIGRATION_14_15).use { db ->
                assertOriginal(db, before)
                assertScopes(db)
                assertIntegrity(db)
            }
            var epoch = ""
            openRoom(name).useRoom { room ->
                val db = room.openHelper.writableDatabase
                assertOriginal(db, before)
                assertScopes(db)
                epoch = checkNotNull(room.ledgerControlDao().read()).epoch
                assertThat(epoch).isNotEmpty()
                assertThat(room.ledgerControlDao().read()?.phase).isEqualTo("IDLE")
                assertThat(room.sharedSyncCursorDao().read("ACCOUNT:A", "shared")).isNull()
            }
            openRoom(name).useRoom { room ->
                assertOriginal(room.openHelper.writableDatabase, before)
                assertScopes(room.openHelper.writableDatabase)
                assertThat(room.ledgerControlDao().read()?.epoch).isEqualTo(epoch)
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test
    fun scopedSyncIndicesAllowSameServerRowAcrossAccountsButRejectSameScopeDuplicates() = runTest {
        val name = "v15_scoped_indices.db"
        val context = RuntimeEnvironment.getApplication()
        try {
            helper.createDatabase(name, 14).use { seedGraph(it) }
            openRoom(name).useRoom { room ->
                val db = room.openHelper.writableDatabase
                for ((walletId, txId, scope) in listOf(
                    Triple(50L, 501L, "ACCOUNT:A"), Triple(60L, 601L, "ACCOUNT:B"),
                )) {
                    wallet(db, walletId, "shared", shared = true, status = "SYNCED")
                    db.execSQL("UPDATE wallets SET scope_key=? WHERE id=?", arrayOf(scope, walletId))
                    db.execSQL(
                        "INSERT INTO transactions(id,amount_cents,type,category,note,occurred_at,wallet_id,created_at," +
                            "remote_id,operation_id,sync_status,scope_key) VALUES(?,100,'EXPENSE','OTHER','synthetic',1,?,1," +
                            "'server-row','server-op','SYNCED',?)",
                        arrayOf(txId, walletId, scope),
                    )
                }
                assertThat(scopeIds(db, "transactions", "ACCOUNT:A")).containsExactly(501L)
                assertThat(scopeIds(db, "transactions", "ACCOUNT:B")).containsExactly(601L)
                assertFailsWith<SQLiteConstraintException> {
                    db.execSQL(
                        "INSERT INTO transactions(id,amount_cents,type,category,note,occurred_at,wallet_id,created_at," +
                            "remote_id,sync_status,scope_key) VALUES(502,100,'EXPENSE','OTHER','synthetic',1,50,1," +
                            "'server-row','SYNCED','ACCOUNT:A')",
                    )
                }
                assertFailsWith<SQLiteConstraintException> {
                    db.execSQL(
                        "INSERT INTO transactions(id,amount_cents,type,category,note,occurred_at,wallet_id,created_at," +
                            "operation_id,sync_status,scope_key) VALUES(503,100,'EXPENSE','OTHER','synthetic',1,50,1," +
                            "'server-op','SYNCED','ACCOUNT:A')",
                    )
                }
                assertFailsWith<SQLiteConstraintException> {
                    db.execSQL(
                        "INSERT INTO transactions(id,amount_cents,type,category,note,occurred_at,wallet_id,created_at," +
                            "operation_id,scope_key) VALUES(504,100,'EXPENSE','OTHER','synthetic',1,1,1,'capture-op','LOCAL')",
                    )
                }
                room.sharedSyncCursorDao().upsert(SharedSyncCursorEntity("ACCOUNT:A", "shared", 100L, "a"))
                room.sharedSyncCursorDao().upsert(SharedSyncCursorEntity("ACCOUNT:B", "shared", 200L, "b"))
                assertThat(room.sharedSyncCursorDao().read("ACCOUNT:A", "shared")?.updatedAtEpochMs).isEqualTo(100L)
                assertThat(room.sharedSyncCursorDao().read("ACCOUNT:B", "shared")?.updatedAtEpochMs).isEqualTo(200L)
                room.sharedSyncCursorDao().delete("ACCOUNT:B", "shared")
                assertThat(room.sharedSyncCursorDao().read("ACCOUNT:A", "shared")?.updatedRemoteId).isEqualTo("a")
                assertThat(room.sharedSyncCursorDao().read("ACCOUNT:B", "shared")).isNull()
                assertIntegrity(db)
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test
    fun ledgerEpochAndPhaseCommitTogetherWithLedgerAndReceiptDeletionAndSurviveRoomReopen() = runTest {
        val name = "v15_ledger_epoch.db"
        val context = RuntimeEnvironment.getApplication()
        try {
            helper.createDatabase(name, 14).use { db ->
                wallet(db, 1)
                transaction(db, 11, 1, op = "capture-op")
                billSplit(db, 1, 11)
                db.execSQL("INSERT INTO bill_split_create_receipts VALUES('old-request',11,'old-hash')")
            }
            val oldEpoch = openRoom(name).useRoom { room ->
                val control = checkNotNull(room.ledgerControlDao().read())
                assertFailsWith<IllegalStateException> {
                    room.withTransaction {
                        room.transactionDao().deleteAll()
                        check(room.ledgerControlDao().markLedgerCommitted(control.epoch, "new-epoch", "restore-id", "{}") == 1)
                        error("synthetic precommit failure")
                    }
                }
                assertThat(room.ledgerControlDao().read()).isEqualTo(control)
                assertThat(room.billSplitDao().getCreateReceipt("old-request")).isNotNull()
                assertThat(room.transactionDao().getById(11L)).isNotNull()
                room.withTransaction {
                    room.transactionDao().deleteAll()
                    val db = room.openHelper.writableDatabase
                    transaction(db, 11, 1, op = "capture-op")
                    db.execSQL("UPDATE transactions SET scope_key='LOCAL' WHERE id=11")
                    check(room.ledgerControlDao().markLedgerCommitted(control.epoch, "new-epoch", "restore-id", "{}") == 1)
                }
                control.epoch
            }
            openRoom(name).useRoom { room ->
                val control = checkNotNull(room.ledgerControlDao().read())
                assertThat(control.epoch).isEqualTo("new-epoch")
                assertThat(control.epoch).isNotEqualTo(oldEpoch)
                assertThat(control.phase).isEqualTo("LEDGER_COMMITTED")
                assertThat(control.settingsPayload).isEqualTo("{}")
                assertThat(room.transactionDao().getById(11L)).isNotNull()
                assertThat(room.billSplitDao().getCreateReceipt("old-request")).isNull()
                assertThat(room.ledgerControlDao().markLedgerCommitted(oldEpoch, "other", "old", "{}")).isEqualTo(0)
                assertThat(room.ledgerControlDao().complete("new-epoch", "restore-id")).isEqualTo(0)
                assertThat(room.ledgerControlDao().recordFailure("new-epoch", "restore-id", "SETTINGS_IO")).isEqualTo(1)
                assertThat(room.ledgerControlDao().read()?.phase).isEqualTo("LEDGER_COMMITTED")
                assertThat(room.ledgerControlDao().markSettingsApplied("new-epoch", "restore-id")).isEqualTo(1)
                assertThat(room.ledgerControlDao().complete("old-epoch", "restore-id")).isEqualTo(0)
                assertThat(room.ledgerControlDao().complete("new-epoch", "restore-id")).isEqualTo(1)
                assertIntegrity(room.openHelper.writableDatabase)
            }
            openRoom(name).useRoom { room ->
                val control = checkNotNull(room.ledgerControlDao().read())
                assertThat(control.epoch).isEqualTo("new-epoch")
                assertThat(control.phase).isEqualTo("IDLE")
                assertThat(control.restoreId).isNull()
                assertThat(control.settingsPayload).isNull()
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test
    fun freshSchemaSeedsOneEpochOnlyAtCreationAndKeepsItAcrossCloseReopen() = runTest {
        val name = "v15_fresh_control.db"
        val context = RuntimeEnvironment.getApplication()
        try {
            val first = openRoom(name).useRoom { checkNotNull(it.ledgerControlDao().read()) }
            val second = openRoom(name).useRoom { room ->
                assertThat(scalar(room.openHelper.writableDatabase, "SELECT COUNT(*) FROM ledger_control")).isEqualTo(1L)
                checkNotNull(room.ledgerControlDao().read())
            }
            assertThat(first.epoch).isNotEmpty()
            assertThat(second).isEqualTo(first)
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test
    fun realRoomOpenFailureRollsBackScopeDdlAndOriginalRows_thenExplicitFixtureRepairMigrates() {
        val name = "v15_migration_rollback.db"
        val context = RuntimeEnvironment.getApplication()
        try {
            val before = helper.createDatabase(name, 14).use { db ->
                seedGraph(db)
                // Deliberate synthetic schema damage after the migration's scope
                // writes would cause CREATE ledger_control to fail.
                db.execSQL("CREATE TABLE ledger_control (id INTEGER PRIMARY KEY)")
                snapshotOriginal(db)
            }
            repeat(2) {
                openRoom(name).useRoom { room ->
                    assertFailsWith<Exception> { room.openHelper.writableDatabase }
                }
                SQLiteDatabase.openDatabase(
                    context.getDatabasePath(name).absolutePath, null, SQLiteDatabase.OPEN_READONLY,
                ).use { raw ->
                    assertThat(raw.version).isEqualTo(14)
                    raw.rawQuery("PRAGMA table_info(wallets)", null).use { cursor ->
                        val columns = buildList {
                            while (cursor.moveToNext()) add(cursor.getString(1))
                        }
                        assertThat(columns).doesNotContain("scope_key")
                    }
                    for ((table, projection) in before) {
                        val columns = projection.columns.joinToString(",") { "`$it`" }
                        raw.rawQuery("SELECT $columns FROM `$table` ORDER BY 1", null).use { cursor ->
                            val rows = buildList {
                                while (cursor.moveToNext()) add(projection.columns.indices.map { index ->
                                    if (cursor.isNull(index)) null else cursor.getString(index)
                                })
                            }
                            assertThat(rows).isEqualTo(projection.rows)
                        }
                    }
                }
            }
            // Test-only repair. No production auto-repair or data deletion.
            SQLiteDatabase.openDatabase(
                context.getDatabasePath(name).absolutePath, null, SQLiteDatabase.OPEN_READWRITE,
            ).use { it.execSQL("DROP TABLE ledger_control") }
            openRoom(name).useRoom { room ->
                assertOriginal(room.openHelper.writableDatabase, before)
                assertScopes(room.openHelper.writableDatabase)
                assertIntegrity(room.openHelper.writableDatabase)
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    private inline fun <T> NotePayDatabase.useRoom(block: (NotePayDatabase) -> T): T =
        try {
            block(this)
        } finally {
            close()
        }

    private fun openRoom(name: String): NotePayDatabase = Room.databaseBuilder(
        RuntimeEnvironment.getApplication(), NotePayDatabase::class.java, name,
    ).addMigrations(NotePayDatabase.MIGRATION_14_15)
        .addCallback(NotePayDatabase.LEDGER_CONTROL_CREATE_CALLBACK)
        .build()

    private fun seedGraph(db: SupportSQLiteDatabase) {
        wallet(db, 1)
        wallet(db, 2, "shared", shared = true, status = "SYNCED")
        wallet(db, 3, "revoked", shared = false)
        for (id in 4L..11L) wallet(db, id)
        // v14 wallet remote IDs were not unique; both legacy rows must survive.
        wallet(db, 12, "shared", shared = true, status = "SYNCED")
        transaction(db, 11, 1, op = "capture-op")
        transaction(db, 12, 1, group = "all-local")
        transaction(db, 111, 11, group = "all-local", type = "INCOME")
        transaction(db, 21, 2, remote = "server-row", op = "server-op", status = "SYNCED", author = "not-cache-owner", type = "INCOME")
        transaction(db, 22, 2, group = "mixed", status = "SYNCED", type = "INCOME")
        transaction(db, 31, 3, remote = "revoked-row", status = "SYNCED")
        transaction(db, 41, 4, group = "mixed")
        transaction(db, 42, 4, group = "mixed-transitive")
        transaction(db, 101, 10, group = "mixed-transitive", type = "INCOME")
        transaction(db, 51, 5)
        transaction(db, 61, 6)
        transaction(db, 71, 7)
        transaction(db, 81, 8)
        transaction(db, 91, 9)
        billSplit(db, 1, 11)
        billSplit(db, 2, 71, reconciliation = 21)
        billSplit(db, 3, 91, reconciliation = 9999)
        db.execSQL("INSERT INTO bill_split_create_receipts VALUES('local-request',11,'local-hash')")
        db.execSQL("INSERT INTO bill_split_create_receipts VALUES('legacy-request',71,'legacy-hash')")
        debt(db, 1, null)
        debt(db, 2, 2)
        debt(db, 3, 8)
        debt(db, 4, null)
        payment(db, 1, 2, 6, 61)
        payment(db, 2, 3, 8, 81)
        payment(db, 3, 4, 9998, null) // wallet_id has no FK in v14.
        queue(db, "unknown-op", "9999", "lost", """{"localTransactionId":51}""", "FAILED", 8)
        queue(db, "orphan-confirmed", "9997", "gone", "{not-json", "SYNCED", 2)
        db.execSQL(
            "INSERT INTO subscriptions(id,name,amount_cents,category,next_due_date,repeat_months,remind_days_before," +
                "note,is_active,created_at) VALUES(1,'synthetic',100,'OTHER',1,1,1,'',1,1)",
        )
    }

    private fun wallet(
        db: SupportSQLiteDatabase,
        id: Long,
        remote: String? = null,
        shared: Boolean = false,
        status: String = "LOCAL_ONLY",
    ) = db.execSQL(
        "INSERT INTO wallets(id,name,initial_balance_cents,icon_key,color_key,is_active,created_at,remote_id,is_shared,sync_status) " +
            "VALUES(?,'synthetic wallet',1000,'wallet','green',0,1,?,?,?)",
        arrayOf(id, remote, if (shared) 1 else 0, status),
    )

    private fun transaction(
        db: SupportSQLiteDatabase,
        id: Long,
        wallet: Long,
        remote: String? = null,
        op: String? = null,
        status: String = "LOCAL_ONLY",
        author: String? = null,
        group: String? = null,
        type: String = "EXPENSE",
    ) = db.execSQL(
        "INSERT INTO transactions(id,amount_cents,type,category,note,occurred_at,wallet_id,created_at," +
            "remote_id,operation_id,sync_status,created_by_user_id,is_internal_transfer,transfer_group_id) " +
            "VALUES(?,100,?,'OTHER','synthetic',1,?,1,?,?,?,?,?,?)",
        arrayOf(id, type, wallet, remote, op, status, author, if (group == null) 0 else 1, group),
    )

    private fun billSplit(db: SupportSQLiteDatabase, id: Long, transaction: Long, reconciliation: Long? = null) =
        db.execSQL(
            "INSERT INTO bill_splits(id,transaction_id,debtor_name,amount_cents,is_paid,memo_code,paid_at,created_at,reconciliation_tx_id) " +
                "VALUES(?,?,'synthetic',100,?,'memo',?,1,?)",
            arrayOf(id, transaction, if (reconciliation == null) 0 else 1, reconciliation?.let { 1L }, reconciliation),
        )

    private fun debt(db: SupportSQLiteDatabase, id: Long, wallet: Long?) = db.execSQL(
        "INSERT INTO debts(id,person_name,type,original_amount_cents,wallet_id,created_at,note,is_settled) " +
            "VALUES(?,'synthetic','LEND',1000,?,1,'',0)",
        arrayOf(id, wallet),
    )

    private fun payment(db: SupportSQLiteDatabase, id: Long, debt: Long, wallet: Long?, transaction: Long?) =
        db.execSQL(
            "INSERT INTO debt_payments(id,debt_id,amount_cents,wallet_id,paid_at,note,transaction_id) VALUES(?,?,100,?,1,'',?)",
            arrayOf(id, debt, wallet, transaction),
        )

    private fun queue(db: SupportSQLiteDatabase, op: String, entity: String, wallet: String, json: String, status: String, retries: Int) =
        db.execSQL(
            "INSERT INTO sync_outbox(operation_id,entity_type,entity_id,wallet_remote_id,action,payload_json,status," +
                "retry_count,last_error,created_at_epoch_ms,updated_at_epoch_ms) VALUES(?,'TRANSACTION',?,?,'UPSERT',?,?,?,'synthetic',1,2)",
            arrayOf(op, entity, wallet, json, status, retries),
        )

    private data class Projection(val columns: List<String>, val rows: List<List<String?>>)

    private fun snapshotOriginal(db: SupportSQLiteDatabase): Map<String, Projection> =
        listOf("wallets", "transactions", "bill_splits", "bill_split_create_receipts", "debts", "debt_payments", "subscriptions", "sync_outbox")
            .associateWith { table ->
                db.query("SELECT * FROM `$table` ORDER BY 1").use { cursor ->
                    Projection(cursor.columnNames.toList(), buildList {
                        while (cursor.moveToNext()) add(cursor.columnNames.indices.map {
                            if (cursor.isNull(it)) null else cursor.getString(it)
                        })
                    })
                }
            }

    private fun assertOriginal(db: SupportSQLiteDatabase, expected: Map<String, Projection>) {
        for ((table, projection) in expected) {
            val columns = projection.columns.joinToString(",") { "`$it`" }
            val actual = db.query("SELECT $columns FROM `$table` ORDER BY 1").use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(projection.columns.indices.map {
                        if (cursor.isNull(it)) null else cursor.getString(it)
                    })
                }
            }
            assertThat(actual).isEqualTo(projection.rows)
        }
    }

    private fun scopeIds(db: SupportSQLiteDatabase, table: String, scope: String): List<Long> =
        db.query("SELECT id FROM `$table` WHERE scope_key=? ORDER BY id", arrayOf(scope)).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(cursor.getLong(0))
            }
        }

    private fun assertScopes(db: SupportSQLiteDatabase) {
        assertThat(scopeIds(db, "wallets", "LOCAL")).containsExactly(1L, 8L, 11L)
        assertThat(scopeIds(db, "wallets", "QUARANTINE")).containsExactly(2L, 3L, 4L, 5L, 6L, 7L, 9L, 10L, 12L)
        assertThat(scopeIds(db, "transactions", "LOCAL")).containsExactly(11L, 12L, 81L, 111L)
        assertThat(scopeIds(db, "bill_splits", "LOCAL")).containsExactly(1L)
        assertThat(scopeIds(db, "debts", "LOCAL")).containsExactly(1L, 3L)
        assertThat(scopeIds(db, "debt_payments", "LOCAL")).containsExactly(2L)
        assertThat(scalar(db, "SELECT COUNT(*) FROM sync_outbox WHERE scope_key='QUARANTINE'")).isEqualTo(2L)
        assertThat(scalar(db, "SELECT COUNT(*) FROM wallets WHERE scope_key LIKE 'ACCOUNT:%'")).isEqualTo(0L)
        assertThat(scalar(db, "SELECT COUNT(*) FROM transactions WHERE scope_key LIKE 'ACCOUNT:%'")).isEqualTo(0L)
        assertThat(scalar(db, "SELECT COUNT(*) FROM bill_split_create_receipts")).isEqualTo(2L)
    }

    private fun scalar(db: SupportSQLiteDatabase, sql: String): Long = db.query(sql).use { cursor ->
        check(cursor.moveToFirst())
        cursor.getLong(0)
    }

    private fun assertIntegrity(db: SupportSQLiteDatabase) {
        db.query("PRAGMA foreign_key_check").use { assertThat(it.moveToFirst()).isFalse() }
        db.query("PRAGMA integrity_check").use {
            assertThat(it.moveToFirst()).isTrue()
            assertThat(it.getString(0)).isEqualTo("ok")
        }
    }

    private class WindowsPathCompatibleOpenHelperFactory(
        private val delegate: SupportSQLiteOpenHelper.Factory = FrameworkSQLiteOpenHelperFactory(),
    ) : SupportSQLiteOpenHelper.Factory {
        override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
            val inner = delegate.create(configuration)
            val expectedPath = configuration.name?.let { configuration.context.getDatabasePath(it).absolutePath }
            return object : SupportSQLiteOpenHelper by inner {
                override val databaseName: String?
                    get() = expectedPath ?: inner.databaseName
            }
        }
    }
}
