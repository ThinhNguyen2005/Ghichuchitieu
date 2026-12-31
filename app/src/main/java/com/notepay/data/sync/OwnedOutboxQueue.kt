package com.notepay.data.sync

import com.notepay.data.local.LedgerAuthority
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.entity.SyncOutboxEntity
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.remote.supabase.dto.OutboxTransactionPayload
import com.notepay.domain.model.OperationIdentifierUnavailableException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json

/** Enqueue in the same scoped Room transaction as the ledger mutation. */
@Singleton
class OwnedOutboxQueue @Inject constructor(
    private val database: NotePayDatabase,
    private val authority: LedgerAuthority,
    private val json: Json,
) {
    internal suspend fun enqueue(transaction: TransactionEntity) {
        val permit = authority.transactionPermit()
        val actor = checkNotNull(permit.actor)
        val dao = database.scopedLedgerDao()
        val wallet = checkNotNull(dao.getWallet(actor.scopeKey, transaction.walletId))
        val op = checkNotNull(transaction.operationId)
        val remoteWalletId = checkNotNull(wallet.remoteId)
        require(wallet.scopeKey == actor.scopeKey && transaction.scopeKey == actor.scopeKey &&
            transaction.syncStatus == "PENDING" && transaction.updatedAtEpochMs > 0 &&
            (wallet.sharedRole == "OWNER" ||
                wallet.sharedRole == "EDITOR" && transaction.createdByUserId == actor.subject.toString()))
        val old = dao.getOwnedOutbox(actor.scopeKey, op)
        if (old == null && dao.hasOutboxReservation(op)) {
            // The server uses a global UUID and the local queue preserves that
            // contract. Never replace another scope's row or invent a retry ID.
            throw OperationIdentifierUnavailableException()
        }
        val payload = OutboxTransactionPayload(
            operationId = op, remoteId = transaction.remoteId,
            localTransactionId = transaction.id, walletRemoteId = remoteWalletId,
            type = transaction.type, amountMinor = transaction.amountCents, categoryId = transaction.category,
            note = transaction.note, occurredAtEpochMs = transaction.occurredAt,
            updatedAtEpochMs = transaction.updatedAtEpochMs, deletedAtEpochMs = transaction.deletedAtEpochMs,
            createdByName = transaction.createdByName.orEmpty(),
        )
        val serialized = json.encodeToString(OutboxTransactionPayload.serializer(), payload)
        if (old?.payloadJson == serialized && old.status == SyncOutboxEntity.STATUS_PENDING) return
        val now = System.currentTimeMillis()
        val candidate = SyncOutboxEntity(
            operationId = op, entityType = SyncOutboxEntity.ENTITY_TYPE_TRANSACTION,
            entityId = transaction.id.toString(), walletRemoteId = remoteWalletId,
            action = if (transaction.deletedAtEpochMs == null) SyncOutboxEntity.ACTION_UPSERT else SyncOutboxEntity.ACTION_DELETE,
            payloadJson = serialized,
            createdAtEpochMs = old?.createdAtEpochMs ?: now,
            updatedAtEpochMs = maxOf(now, (old?.updatedAtEpochMs ?: 0L) + 1L),
            scopeKey = actor.scopeKey,
        )
        if (old == null) dao.insertOutbox(candidate)
        else {
            require(old.entityId == candidate.entityId && old.walletRemoteId == candidate.walletRemoteId &&
                old.entityType == candidate.entityType)
            check(dao.updateOutbox(candidate) == 1)
        }
    }
}
