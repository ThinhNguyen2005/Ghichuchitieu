package com.notepay.data.local

import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import com.notepay.data.local.model.WalletStatsProjection
import com.notepay.data.sync.OwnedOutboxQueue
import com.notepay.domain.model.OperationIdentifierUnavailableException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.transform

/** Staged actual repository adapter. Shared writes remain unavailable until joint actor integration. */
@Singleton
class ScopedTransactionAccess @Inject constructor(
    private val database: NotePayDatabase,
    private val authority: LedgerAuthority,
    private val queue: OwnedOutboxQueue,
) {
    private val dao get() = database.scopedLedgerDao()

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> watch(closed: T, source: (String?) -> Flow<T>): Flow<T> =
        authority.permit.flatMapLatest { permit ->
            if (permit == null) flowOf(closed) else source(permit.accountScope).transform { result ->
                if (authority.permit.value === permit) emit(result)
            }
        }

    fun observeAll(): Flow<List<TransactionEntity>> = watch(emptyList(), dao::observeTransactions)

    fun observeByRange(start: Long, end: Long): Flow<List<TransactionEntity>> =
        watch(emptyList()) { dao.observeByRange(it, start, end) }

    fun observeByWallet(id: Long): Flow<List<TransactionEntity>> =
        watch(emptyList()) { dao.observeByWallet(it, id) }

    fun observeByWalletAndRange(id: Long, start: Long, end: Long): Flow<List<TransactionEntity>> =
        watch(emptyList()) { dao.observeByWalletAndRange(it, id, start, end) }

    fun observeById(id: Long): Flow<TransactionEntity?> =
        watch(null) { dao.observeTransaction(it, id) }

    fun observeAllOccurredDates(): Flow<List<Long>> = watch(emptyList(), dao::observeDates)

    fun observeRecentNonTransfers(since: Long): Flow<List<TransactionEntity>> =
        watch(emptyList()) { dao.observeRecentNonTransfers(it, since) }

    fun observeWalletStats(start: Long, end: Long): Flow<List<WalletStatsProjection>> =
        watch(emptyList()) { dao.observeStats(it, start, end) }

    suspend fun getVisibleById(id: Long): TransactionEntity? {
        val permit = authority.permit.value ?: return null
        return authority.transact(permit) { dao.getTransaction(permit.accountScope, id) }
    }

    suspend fun findRecentSimilar(keyword: String, start: Long, end: Long): List<TransactionEntity> {
        val permit = authority.permit.value ?: return emptyList()
        return authority.transact(permit) { dao.findLocalSimilar(null, keyword, start, end) }
    }

    // All following methods require the exact active transaction permit.
    suspend fun <T> write(block: suspend () -> T): T =
        authority.transact(checkNotNull(authority.permit.value) { "Ledger unavailable" }, block)

    suspend fun getById(id: Long): TransactionEntity? =
        dao.getTransaction(authority.transactionPermit().accountScope, id)

    suspend fun getByOperationId(op: String): TransactionEntity? {
        val permit=authority.transactionPermit()
        val local=dao.getOwnedOperation("LOCAL",op)?.takeIf { dao.getWallet(null,it.walletId)!=null }
        val shared=permit.accountScope?.let { scope ->
            dao.getOwnedOperation(scope,op)?.takeIf { dao.getWallet(scope,it.walletId)?.scopeKey==scope }
        }
        check(local==null || shared==null) { "Ambiguous operation identity" }
        return local ?: shared
    }

    suspend fun getByTransferGroupId(groupId: String): List<TransactionEntity> {
        val permit = authority.transactionPermit()
        val local = dao.getOwnedTransfer("LOCAL", groupId)
        val shared = permit.accountScope?.let { dao.getOwnedTransfer(it, groupId) }.orEmpty()
        check(local.isEmpty() || shared.isEmpty()) { "Ambiguous transfer group" }
        return (local + shared).also { rows ->
            check(rows.all { dao.getWallet(permit.accountScope, it.walletId)?.scopeKey == it.scopeKey })
        }
    }

    suspend fun getWalletInTransaction(id: Long) = dao.getWallet(authority.transactionPermit().accountScope, id)

    suspend fun upsert(incoming: TransactionEntity): Long {
        val permit = authority.transactionPermit()
        val wallet = checkNotNull(dao.getWallet(permit.accountScope, incoming.walletId)) { "Wallet unavailable" }
        val existing = if (incoming.id == 0L) null else
            checkNotNull(dao.getTransaction(permit.accountScope, incoming.id)) { "Transaction unavailable" }
        require(existing == null || existing.scopeKey == wallet.scopeKey)
        if (existing != null && dao.hasDebtPaymentLink(existing.id)) {
            require(preservesDebtPayment(existing, incoming)) { "Transaction has linked financial history" }
        }
        if (wallet.scopeKey!="LOCAL" && (incoming.isInternalTransfer || incoming.transferGroupId!=null))
            throw com.notepay.domain.model.SharedTransferUnsupportedException()
        if (wallet.scopeKey == "LOCAL") {
            require(incoming.remoteId == null && incoming.syncStatus == "LOCAL_ONLY" &&
                incoming.createdByUserId == null && incoming.createdByName == null && incoming.deletedAtEpochMs == null)
        } else {
            validateSharedWrite(checkNotNull(permit.actor), wallet, incoming, existing)
        }
        val owned = incoming.copy(scopeKey = wallet.scopeKey)
        val id = if (owned.id == 0L) {
            // A newly created ledger/outbox operation must not alias an existing
            // provider UUID or hidden receipt, even when local owner scopes differ.
            // Authorized exact retries are resolved before this insertion path.
            val operationId = owned.operationId
            if (operationId != null && dao.hasOperationReservation(operationId)) {
                throw OperationIdentifierUnavailableException()
            }
            dao.insertTransaction(owned)
        } else {
            check(dao.updateTransaction(owned) == 1)
            owned.id
        }
        if (owned.scopeKey != "LOCAL") queue.enqueue(owned.copy(id = id))
        return id
    }

    private fun preservesDebtPayment(existing: TransactionEntity, incoming: TransactionEntity): Boolean =
        existing.walletId == incoming.walletId && existing.amountCents == incoming.amountCents &&
            existing.type == incoming.type && existing.deletedAtEpochMs == incoming.deletedAtEpochMs &&
            existing.isInternalTransfer == incoming.isInternalTransfer && existing.transferGroupId == incoming.transferGroupId

    private fun validateSharedWrite(
        actor: LedgerAuthority.VerifiedActor,
        wallet: WalletEntity,
        incoming: TransactionEntity,
        existing: TransactionEntity?,
    ) {
        require(wallet.scopeKey == actor.scopeKey && incoming.syncStatus == "PENDING" &&
            incoming.operationId?.isNotBlank() == true && incoming.updatedAtEpochMs > 0 &&
            incoming.deletedAtEpochMs == null &&
            (wallet.sharedRole == "OWNER" ||
                (wallet.sharedRole == "EDITOR" &&
                    (existing?.createdByUserId ?: incoming.createdByUserId) == actor.subject.toString())))
        require(existing == null || existing.remoteId == incoming.remoteId &&
            existing.createdByUserId == incoming.createdByUserId && existing.operationId == incoming.operationId)
        if (existing == null) require(incoming.remoteId == null && incoming.createdByUserId == actor.subject.toString())
    }

    suspend fun delete(id: Long) {
        checkNotNull(dao.getTransaction(null, id)) { "Local transaction not found" }
        check(dao.deleteLocalTransaction(id) == 1) { "Transaction has linked financial history" }
    }

    suspend fun deleteTransferGroup(groupId: String) {
        val pair = getByTransferGroupId(groupId)
        check(pair.size == 2)
        pair.forEach { delete(it.id) }
    }
}
