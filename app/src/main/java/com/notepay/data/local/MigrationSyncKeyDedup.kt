package com.notepay.data.local

import androidx.sqlite.db.SupportSQLiteDatabase
import org.json.JSONObject

/**
 * v10 allowed duplicate sync keys. Preserve dependent references when the rows
 * are indistinguishable except for the local primary key and have a nonblank
 * shared sync identity. Conflicting rows cannot be resolved safely, even without
 * dependents: Room rolls back the migration rather than deleting money records.
 */
internal object MigrationSyncKeyDedup {
    fun run(db: SupportSQLiteDatabase) {
        // Preserve the previous two-pass ordering and MAX(id) survivor policy.
        deduplicate(db, "remote_id")
        deduplicate(db, "operation_id")
    }

    private data class Duplicate(
        val oldId: Long,
        val keepId: Long,
        val equivalent: Boolean,
    )

    private fun deduplicate(db: SupportSQLiteDatabase, key: String) {
        val duplicates = findDuplicates(db, key)
        duplicates.forEach { duplicate ->
            check(duplicate.equivalent) { "Cannot safely deduplicate conflicting v10 transactions" }
            val refs = hasLinkedRows(db, duplicate.oldId)
            val outbox = findLinkedOutbox(db, duplicate)
            if (refs) {
                db.execSQL(
                    "UPDATE bill_splits SET transaction_id = ? WHERE transaction_id = ?",
                    arrayOf(duplicate.keepId, duplicate.oldId),
                )
                db.execSQL(
                    "UPDATE debt_payments SET transaction_id = ? WHERE transaction_id = ?",
                    arrayOf(duplicate.keepId, duplicate.oldId),
                )
            }
            outbox.forEach { row ->
                row.payload.put("localTransactionId", duplicate.keepId)
                db.execSQL(
                    "UPDATE sync_outbox SET entity_id = ?, payload_json = ? WHERE operation_id = ?",
                    arrayOf(duplicate.keepId.toString(), row.payload.toString(), row.operationId),
                )
            }
            db.execSQL("DELETE FROM transactions WHERE id = ?", arrayOf(duplicate.oldId))
        }
    }

    private fun findDuplicates(db: SupportSQLiteDatabase, key: String): List<Duplicate> {
        // Compare every v10 data column, including nullable sync and transfer metadata.
        val columns = listOf(
            "amount_cents", "type", "category", "note", "occurred_at", "wallet_id", "created_at",
            "is_auto_capture", "is_internal_transfer", "transfer_group_id", "remote_id",
            "operation_id", "sync_status", "created_by_user_id", "created_by_name",
            "updated_at_epoch_ms", "deleted_at_epoch_ms",
        )
        val equality = columns.joinToString(" AND ") { "old.$it IS keep.$it" }
        return db.query(
            """
            SELECT old.id, keep.id, ($equality), keep.remote_id, keep.operation_id
            FROM transactions old
            JOIN (
                SELECT $key AS sync_key, MAX(id) AS keep_id FROM transactions
                WHERE $key IS NOT NULL GROUP BY $key HAVING COUNT(*) > 1
            ) mapping ON mapping.sync_key = old.$key AND mapping.keep_id != old.id
            JOIN transactions keep ON keep.id = mapping.keep_id
            """.trimIndent(),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val hasIdentity = !cursor.getString(3).isNullOrBlank() || !cursor.getString(4).isNullOrBlank()
                    add(Duplicate(cursor.getLong(0), cursor.getLong(1), cursor.getInt(2) != 0 && hasIdentity))
                }
            }
        }
    }

    private fun hasLinkedRows(db: SupportSQLiteDatabase, transactionId: Long): Boolean =
        db.query(
            """
            SELECT 1 FROM bill_splits WHERE transaction_id = ?
            UNION ALL
            SELECT 1 FROM debt_payments WHERE transaction_id = ?
            LIMIT 1
            """.trimIndent(),
            arrayOf(transactionId, transactionId),
        ).use { it.moveToFirst() }

    private data class LinkedOutbox(val operationId: String, val payload: JSONObject)

    private fun findLinkedOutbox(db: SupportSQLiteDatabase, duplicate: Duplicate): List<LinkedOutbox> =
        db.query(
            "SELECT operation_id, entity_id, payload_json, wallet_remote_id, action FROM sync_outbox WHERE entity_type = 'TRANSACTION'",
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val operationId = cursor.getString(0)
                    val entityMatches = cursor.getString(1) == duplicate.oldId.toString()
                    val payload = runCatching { JSONObject(cursor.getString(2)) }.getOrNull()
                    val payloadMatches = payload?.optLong("localTransactionId") == duplicate.oldId
                    if (entityMatches || payloadMatches) {
                        check(entityMatches && payloadMatches && payload != null &&
                            payload.requiredLong("localTransactionId") == duplicate.oldId &&
                            operationId.isNotBlank() && payload.requiredText("operationId") == operationId &&
                            cursor.getString(3).isNotBlank() && payload.requiredText("walletRemoteId") == cursor.getString(3) &&
                            payloadMatchesSurvivor(db, duplicate.keepId, payload, cursor.getString(4))
                        ) { "Cannot safely migrate linked v10 outbox item" }
                        add(LinkedOutbox(operationId, payload))
                    }
                }
            }
        }

    private fun payloadMatchesSurvivor(db: SupportSQLiteDatabase, keepId: Long, payload: JSONObject, action: String): Boolean {
        val deletedAt = if (payload.isNull("deletedAtEpochMs")) null else payload.requiredLong("deletedAtEpochMs")
        val remoteId = if (payload.isNull("remoteId")) null else payload.requiredText("remoteId")
        if (action != (if (deletedAt == null) "UPSERT" else "DELETE")) return false
        return db.query(
            """
            SELECT 1 FROM transactions t JOIN wallets w ON w.id = t.wallet_id
            WHERE t.id = ? AND t.operation_id = ? AND t.remote_id IS ?
              AND w.remote_id = ? AND t.updated_at_epoch_ms = ? AND t.deleted_at_epoch_ms IS ?
              AND t.amount_cents = ? AND t.type = ? AND t.category = ?
              AND t.note = ? AND t.occurred_at = ? AND COALESCE(t.created_by_name, '') = ?
            """.trimIndent(),
            arrayOf(
                keepId, payload.requiredText("operationId"), remoteId, payload.requiredText("walletRemoteId"),
                payload.requiredLong("updatedAtEpochMs"), deletedAt, payload.requiredLong("amountMinor"),
                payload.requiredText("type"), payload.requiredText("categoryId"), payload.requiredText("note"),
                payload.requiredLong("occurredAtEpochMs"), if (payload.has("createdByName")) payload.requiredText("createdByName") else "",
            ),
        ).use { it.moveToFirst() }
    }

    private fun JSONObject.requiredText(key: String): String =
        get(key) as? String ?: error("Invalid v10 outbox text field")

    private fun JSONObject.requiredLong(key: String): Long = when (val value = get(key)) {
        is Long -> value
        is Int -> value.toLong()
        else -> error("Invalid v10 outbox integer field")
    }
}
