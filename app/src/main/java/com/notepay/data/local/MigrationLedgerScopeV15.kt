package com.notepay.data.local

import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import org.json.JSONException
import org.json.JSONObject
import java.util.UUID

/**
 * Staged 14 -> 15 schema migration. No legacy cache owner is inferred from an
 * author, current login, wallet role, or remote ID. Existing rows are preserved.
 * A relationship component with ambiguous ownership remains quarantined.
 *
 * This migration is deliberately NOT a release by itself: every read/write,
 * sync actor and restore entry point must enforce scope + epoch before use.
 */
internal object MigrationLedgerScopeV15 {

    private enum class Table(val sqlName: String) {
        WALLET("wallets"),
        TRANSACTION("transactions"),
        BILL_SPLIT("bill_splits"),
        DEBT("debts"),
        DEBT_PAYMENT("debt_payments"),
    }

    private data class Node(val table: Table, val id: Long)

    private class Graph {
        private val parent = linkedMapOf<Node, Node>()
        private val rank = mutableMapOf<Node, Int>()
        private val unsafe = linkedSetOf<Node>()

        fun add(node: Node) {
            check(parent.put(node, node) == null)
            rank[node] = 0
        }

        fun mark(node: Node) {
            if (node in parent) unsafe += node
        }

        fun link(left: Node, right: Node) {
            check(left in parent)
            if (right !in parent) {
                mark(left)
                return
            }
            val a = root(left)
            val b = root(right)
            if (a == b) return
            val ra = rank.getValue(a)
            val rb = rank.getValue(b)
            if (ra < rb) {
                parent[a] = b
            } else {
                parent[b] = a
                if (ra == rb) rank[a] = ra + 1
            }
        }

        fun localNodes(): List<Node> {
            val unsafeRoots = unsafe.mapTo(hashSetOf(), ::root)
            return parent.keys.filter { root(it) !in unsafeRoots }
        }

        private fun root(node: Node): Node {
            var current = node
            while (parent.getValue(current) != current) current = parent.getValue(current)
            val result = current
            current = node
            while (parent.getValue(current) != current) {
                val next = parent.getValue(current)
                parent[current] = result
                current = next
            }
            return result
        }
    }

    private class RemoteReferences {
        val wallets = mutableMapOf<String, MutableList<Node>>()
        val transactionOps = mutableMapOf<String, Node>()
        val transactionRemoteIds = mutableMapOf<String, Node>()

        fun addWallet(remoteId: String, node: Node) {
            wallets.getOrPut(remoteId) { mutableListOf() }.add(node)
        }
    }

    fun run(db: SupportSQLiteDatabase) {
        addScopeColumns(db)
        val graph = createGraph(db)
        val refs = RemoteReferences()
        classifyWallets(db, graph, refs)
        classifyTransactions(db, graph, refs)
        linkFinancialRelations(db, graph)
        quarantineOutboxReferences(db, graph, refs)
        persistLocalComponents(db, graph.localNodes())
        replaceSyncIndices(db)
        createMetadataTables(db)
        seedLedgerControl(db)
    }

    private fun addScopeColumns(db: SupportSQLiteDatabase) {
        val tables = Table.entries.map { it.sqlName } + "sync_outbox"
        for (table in tables) {
            db.execSQL("ALTER TABLE `$table` ADD COLUMN `scope_key` TEXT NOT NULL DEFAULT 'QUARANTINE'")
        }
    }

    private fun createGraph(db: SupportSQLiteDatabase): Graph = Graph().apply {
        for (table in Table.entries) {
            db.query("SELECT id FROM `${table.sqlName}`").use { cursor ->
                while (cursor.moveToNext()) add(Node(table, cursor.getLong(0)))
            }
        }
    }

    private fun classifyWallets(db: SupportSQLiteDatabase, graph: Graph, refs: RemoteReferences) {
        db.query("SELECT id,remote_id,is_shared,sync_status,shared_role FROM wallets").use { cursor ->
            while (cursor.moveToNext()) {
                val node = Node(Table.WALLET, cursor.getLong(0))
                if (!cursor.isNull(1)) refs.addWallet(cursor.getString(1), node)
                if (LegacyRowClassifier.hasWalletOwnershipMarkers(cursor)) graph.mark(node)
            }
        }
    }

    private fun classifyTransactions(db: SupportSQLiteDatabase, graph: Graph, refs: RemoteReferences) {
        val transferFirst = mutableMapOf<String, Node>()
        db.query(
            "SELECT id,wallet_id,remote_id,operation_id,sync_status,created_by_user_id," +
                "created_by_name,deleted_at_epoch_ms,transfer_group_id FROM transactions",
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val node = Node(Table.TRANSACTION, cursor.getLong(0))
                graph.link(node, Node(Table.WALLET, cursor.getLong(1)))
                if (!cursor.isNull(2)) refs.transactionRemoteIds[cursor.getString(2)] = node
                if (!cursor.isNull(3)) refs.transactionOps[cursor.getString(3)] = node
                if (LegacyRowClassifier.hasTransactionOwnershipMarkers(cursor)) graph.mark(node)
                LegacyRowClassifier.linkTransferReference(cursor, node, graph, transferFirst)
            }
        }
    }

    /** Cursor-to-legacy-ownership classification, separate from migration orchestration. */
    private object LegacyRowClassifier {
        fun hasWalletOwnershipMarkers(cursor: Cursor): Boolean {
            val remoteOrShared = !cursor.isNull(1) || cursor.getInt(2) != 0
            val remoteStatusOrRole = cursor.getString(3) != "LOCAL_ONLY" || !cursor.isNull(4)
            return remoteOrShared || remoteStatusOrRole
        }

        fun hasTransactionOwnershipMarkers(cursor: Cursor): Boolean {
            val remoteOrSyncStatus = !cursor.isNull(2) || cursor.getString(4) != "LOCAL_ONLY"
            val authorMetadata = !cursor.isNull(5) || !cursor.isNull(6)
            return remoteOrSyncStatus || authorMetadata || !cursor.isNull(7)
        }

        fun linkTransferReference(
            cursor: Cursor, node: Node, graph: Graph, firstByGroup: MutableMap<String, Node>,
        ) {
            if (cursor.isNull(8)) return
            val group = cursor.getString(8)
            if (group.isNotBlank()) firstByGroup.putIfAbsent(group, node)?.let { graph.link(node, it) }
        }
    }

    private fun linkFinancialRelations(db: SupportSQLiteDatabase, graph: Graph) {
        db.query("SELECT id,transaction_id,reconciliation_tx_id FROM bill_splits").use { cursor ->
            while (cursor.moveToNext()) {
                val node = Node(Table.BILL_SPLIT, cursor.getLong(0))
                graph.link(node, Node(Table.TRANSACTION, cursor.getLong(1)))
                if (!cursor.isNull(2)) graph.link(node, Node(Table.TRANSACTION, cursor.getLong(2)))
            }
        }
        db.query("SELECT id,wallet_id FROM debts").use { cursor ->
            while (cursor.moveToNext()) {
                val node = Node(Table.DEBT, cursor.getLong(0))
                if (!cursor.isNull(1)) graph.link(node, Node(Table.WALLET, cursor.getLong(1)))
            }
        }
        db.query("SELECT id,debt_id,wallet_id,transaction_id FROM debt_payments").use { cursor ->
            while (cursor.moveToNext()) {
                val node = Node(Table.DEBT_PAYMENT, cursor.getLong(0))
                graph.link(node, Node(Table.DEBT, cursor.getLong(1)))
                if (!cursor.isNull(2)) graph.link(node, Node(Table.WALLET, cursor.getLong(2)))
                if (!cursor.isNull(3)) graph.link(node, Node(Table.TRANSACTION, cursor.getLong(3)))
            }
        }
    }

    private fun quarantineOutboxReferences(db: SupportSQLiteDatabase, graph: Graph, refs: RemoteReferences) {
        // Every old queue item remains QUARANTINE, including confirmed, failed and exhausted.
        // A row's references are evidence of ambiguity, never evidence of who owns it.
        db.query("SELECT operation_id,entity_id,wallet_remote_id,payload_json FROM sync_outbox").use { cursor ->
            while (cursor.moveToNext()) {
                refs.transactionOps[cursor.getString(0)]?.let(graph::mark)
                cursor.getString(1).toLongOrNull()?.let { graph.mark(Node(Table.TRANSACTION, it)) }
                refs.wallets[cursor.getString(2)].orEmpty().forEach(graph::mark)
                val payload = try {
                    JSONObject(cursor.getString(3))
                } catch (_: JSONException) {
                    continue
                }
                fun value(key: String): String? =
                    if (payload.has(key) && !payload.isNull(key)) payload.opt(key)?.toString() else null
                value("operationId")?.let { refs.transactionOps[it] }?.let(graph::mark)
                value("remoteId")?.let { refs.transactionRemoteIds[it] }?.let(graph::mark)
                value("localTransactionId")?.toLongOrNull()?.let { graph.mark(Node(Table.TRANSACTION, it)) }
                value("walletRemoteId")?.let { refs.wallets[it] }.orEmpty().forEach(graph::mark)
            }
        }
    }

    private fun persistLocalComponents(db: SupportSQLiteDatabase, local: List<Node>) {
        for ((table, nodes) in local.groupBy { it.table }) {
            db.compileStatement(
                "UPDATE `${table.sqlName}` SET scope_key='LOCAL' WHERE id=? AND scope_key='QUARANTINE'",
            ).use { statement ->
                for (node in nodes) {
                    statement.bindLong(1, node.id)
                    check(statement.executeUpdateDelete() == 1)
                }
            }
        }
    }

    private fun replaceSyncIndices(db: SupportSQLiteDatabase) {
        db.execSQL("DROP INDEX IF EXISTS `index_transactions_remote_id`")
        db.execSQL("DROP INDEX IF EXISTS `index_transactions_operation_id`")
        db.execSQL("CREATE UNIQUE INDEX `index_transactions_scope_key_remote_id` ON `transactions` (`scope_key`, `remote_id`)")
        db.execSQL("CREATE UNIQUE INDEX `index_transactions_scope_key_operation_id` ON `transactions` (`scope_key`, `operation_id`)")
        db.execSQL("CREATE INDEX `index_wallets_scope_key_remote_id` ON `wallets` (`scope_key`, `remote_id`)")
        // Wallet remoteId was not unique in v14. A unique migration index would fail
        // on legitimate retained legacy duplicates. New account upsert must enforce
        // unique scope+remote via its own transaction before exposing the row.
        for (table in listOf("bill_splits", "debts", "debt_payments")) {
            db.execSQL("CREATE INDEX `index_${table}_scope_key` ON `$table` (`scope_key`)")
        }
        db.execSQL(
            "CREATE INDEX `index_sync_outbox_scope_key_status_created_at_epoch_ms` " +
                "ON `sync_outbox` (`scope_key`, `status`, `created_at_epoch_ms`)",
        )
    }

    private fun createMetadataTables(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE `ledger_control` (
                `id` INTEGER NOT NULL,
                `epoch` TEXT NOT NULL,
                `phase` TEXT NOT NULL,
                `restore_id` TEXT,
                `settings_payload` TEXT,
                `failure_code` TEXT,
                PRIMARY KEY(`id`)
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE `shared_sync_cursors` (
                `owner_scope` TEXT NOT NULL,
                `wallet_remote_id` TEXT NOT NULL,
                `updated_at_epoch_ms` INTEGER NOT NULL,
                `updated_remote_id` TEXT NOT NULL,
                PRIMARY KEY(`owner_scope`, `wallet_remote_id`)
            )
            """.trimIndent(),
        )
    }

    fun seedLedgerControl(db: SupportSQLiteDatabase) {
        db.execSQL(
            "INSERT INTO ledger_control(id,epoch,phase,restore_id,settings_payload,failure_code) " +
                "VALUES(1,?,'IDLE',NULL,NULL,NULL)",
            arrayOf(UUID.randomUUID().toString()),
        )
    }
}
