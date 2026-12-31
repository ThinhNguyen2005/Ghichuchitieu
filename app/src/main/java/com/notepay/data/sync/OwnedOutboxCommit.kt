package com.notepay.data.sync

import com.notepay.data.local.LedgerAuthority
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.entity.SyncOutboxEntity
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.remote.supabase.LedgerActorTransport
import com.notepay.data.remote.supabase.dto.OutboxTransactionPayload
import com.notepay.data.remote.supabase.dto.RemoteSharedTransactionDto
import com.notepay.data.remote.supabase.dto.UpsertSharedTransactionDto
import com.notepay.domain.shared.SharedWalletPermissionDeniedException
import com.notepay.domain.shared.SharedWalletSessionRequiredException
import kotlinx.coroutines.CancellationException
import io.github.jan.supabase.postgrest.postgrest
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Instant
import kotlinx.serialization.json.Json

/**
 * Staged replacement for the global outbox push/ACK path. The caller must
 * have refreshed authoritative membership for the exact actor before use.
 */
@Singleton
class OwnedOutboxCommit @Inject constructor(
    private val database: NotePayDatabase,
    private val authority: LedgerAuthority,
    private val transport: LedgerActorTransport,
    private val json: Json,
) {
    private data class Snapshot(
        val item: SyncOutboxEntity,
        val tx: TransactionEntity,
        val payload: OutboxTransactionPayload,
    )

    private class Obsolete : IllegalStateException()

    internal suspend fun pushOne(lease: LedgerAuthority.Permit, operationId: String, maxRetries: Int): Boolean {
        val actor = checkNotNull(lease.actor)
        val dao = database.scopedLedgerDao()
        val snapshot = authority.transact(lease) {
            val item = dao.getRetryable(actor.scopeKey, actor.subject.toString(), maxRetries)
                .singleOrNull { it.operationId == operationId } ?: return@transact null
            val transaction = dao.getOwnedOperation(actor.scopeKey, item.operationId) ?: return@transact null
            val payload = json.decodeFromString(OutboxTransactionPayload.serializer(), item.payloadJson)
            requireMatchingPayload(item, transaction, payload)
            Snapshot(item, transaction, payload)
        } ?: return false
        val p = snapshot.payload
        val remote = sendSnapshot(lease, snapshot)
        val remoteId = UUID.fromString(checkNotNull(remote.id)).toString()
        require(remote.walletId == p.walletRemoteId && remote.operationId == p.operationId)
        require(p.remoteId == null || p.remoteId == remoteId)
        require(remote.amountMinor == p.amountMinor && remote.type == p.type &&
            remote.categoryId == p.categoryId && remote.note == p.note &&
            Instant.parse(remote.occurredAt).toEpochMilliseconds() == p.occurredAtEpochMs &&
            remote.deletedAt?.let { Instant.parse(it).toEpochMilliseconds() } == p.deletedAtEpochMs)
        val serverVersion = Instant.parse(checkNotNull(remote.updatedAt)).toEpochMilliseconds()
        val serverAuthor = UUID.fromString(checkNotNull(remote.createdBy)).toString()
        val tx = snapshot.tx
        // A replay or owner edit may change economics, never immutable author.
        // Refuse ACK rather than overwrite locally verified origin.
        require(serverAuthor == tx.createdByUserId) { "Remote transaction origin mismatch" }
        val item = snapshot.item
        return try {
            authority.transact(lease) {
                if (dao.acknowledgeTransaction(
                        actor.scopeKey, actor.subject.toString(), lease.epoch, tx.walletId,
                        item.walletRemoteId, tx.id, item.operationId, tx.updatedAtEpochMs,
                        tx.deletedAtEpochMs, remoteId, serverAuthor,
                        remote.createdByName.ifBlank { null }, serverVersion,
                    ) != 1 ||
                    dao.acknowledgeOutbox(
                        actor.scopeKey, item.operationId, item.entityId, item.walletRemoteId, item.action,
                        item.payloadJson, item.status, item.updatedAtEpochMs, item.retryCount,
                        System.currentTimeMillis(),
                    ) != 1
                ) throw Obsolete()
                true
            }
        } catch (_: Obsolete) {
            false
        }
    }

    private suspend fun sendSnapshot(
        lease: LedgerAuthority.Permit,
        snapshot: Snapshot,
    ): RemoteSharedTransactionDto {
        val p = snapshot.payload
        return try { transport.call(lease) { client ->
            val request = UpsertSharedTransactionDto(
                operationId = p.operationId, walletId = p.walletRemoteId,
                createdByName = p.createdByName, type = p.type, amountMinor = p.amountMinor,
                categoryId = p.categoryId, note = p.note,
                occurredAt = Instant.fromEpochMilliseconds(p.occurredAtEpochMs).toString(),
                updatedAt = Instant.fromEpochMilliseconds(p.updatedAtEpochMs).toString(),
                deletedAt = p.deletedAtEpochMs?.let { Instant.fromEpochMilliseconds(it).toString() },
            )
            client.postgrest["shared_transactions"].upsert(request) {
                onConflict = "operation_id"
                select()
            }.decodeSingle<RemoteSharedTransactionDto>()
        } } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val normalized = normalizeSharedWalletSyncError(error)
            if (normalized !is SharedWalletSessionRequiredException) {
                val code = if (normalized is SharedWalletPermissionDeniedException)
                    SyncOutboxEntity.ERROR_PERMISSION_DENIED else SyncOutboxEntity.ERROR_PUSH_FAILED
                markExactFailure(lease, snapshot, code)
            }
            throw normalized
        }
    }

    private suspend fun markExactFailure(
        lease: LedgerAuthority.Permit, snapshot: Snapshot, errorCode: String,
    ) {
        val dao = database.scopedLedgerDao()
        val actor = checkNotNull(lease.actor)
        val item = snapshot.item
        val tx = snapshot.tx
        try {
            authority.transact(lease) {
                val wallet = checkNotNull(dao.getWallet(actor.scopeKey, tx.walletId))
                require(wallet.scopeKey == actor.scopeKey && wallet.remoteId == item.walletRemoteId)
                if (dao.failOwnedTransaction(
                        actor.scopeKey,tx.walletId,tx.id,item.operationId,tx.updatedAtEpochMs,tx.deletedAtEpochMs,lease.epoch,
                    ) != 1 ||
                    dao.failOwnedOutbox(
                        actor.scopeKey,item.operationId,item.entityId,item.walletRemoteId,item.action,item.payloadJson,
                        item.status,item.updatedAtEpochMs,item.retryCount,errorCode,System.currentTimeMillis(),
                    ) != 1
                ) throw Obsolete()
            }
        } catch (_: Obsolete) {
            // A newer exact version owns the row; do not consume its retry budget.
        }
    }

    private fun requireMatchingPayload(
        item: SyncOutboxEntity,
        tx: TransactionEntity,
        payload: OutboxTransactionPayload,
    ) {
        require(item.operationId == payload.operationId && tx.operationId == payload.operationId &&
            item.entityId == tx.id.toString() && payload.localTransactionId == tx.id &&
            item.walletRemoteId == payload.walletRemoteId && item.scopeKey == tx.scopeKey &&
            payload.remoteId == tx.remoteId && payload.updatedAtEpochMs == tx.updatedAtEpochMs &&
            payload.deletedAtEpochMs == tx.deletedAtEpochMs &&
            payload.type == tx.type && payload.amountMinor == tx.amountCents &&
            payload.categoryId == tx.category && payload.note == tx.note &&
            payload.occurredAtEpochMs == tx.occurredAt &&
            payload.createdByName == tx.createdByName.orEmpty() &&
            (item.action == SyncOutboxEntity.ACTION_DELETE) == (payload.deletedAtEpochMs != null) &&
            item.action in setOf(SyncOutboxEntity.ACTION_DELETE, SyncOutboxEntity.ACTION_UPSERT)
        ) { "Scoped outbox payload mismatch" }
    }
}
