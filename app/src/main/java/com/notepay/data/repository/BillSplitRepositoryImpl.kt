package com.notepay.data.repository

import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.LedgerAuthority
import com.notepay.data.local.ScopedBillSplitAccess
import com.notepay.data.local.entity.BillSplitCreateReceiptEntity
import com.notepay.data.local.entity.BillSplitEntity
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import com.notepay.domain.model.SyncStatus
import com.notepay.data.mapper.BillSplitMapper
import com.notepay.di.IoDispatcher
import com.notepay.domain.billsplit.BillSplitEngine
import com.notepay.domain.model.BillSplit
import com.notepay.domain.model.BillSplitSettlementResult
import com.notepay.domain.model.ReconciledTransactionException
import com.notepay.domain.model.StaleLedgerDraftException
import com.notepay.domain.model.TransactionType
import com.notepay.domain.repository.BillSplitRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.security.MessageDigest
import kotlin.time.Clock
import kotlin.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class BillSplitRepositoryImpl @Inject constructor(
    private val dao: ScopedBillSplitAccess,
    private val mapper: BillSplitMapper,
    private val database: NotePayDatabase,
    @param:IoDispatcher private val dispatcher: CoroutineDispatcher,
    private val authority: LedgerAuthority,
) : BillSplitRepository {

    override fun observeAll(): Flow<List<BillSplit>> =
        dao.observeAll().map { list -> list.map(mapper::toDomain) }.flowOn(dispatcher)

    override fun observeByTransaction(transactionId: Long): Flow<List<BillSplit>> =
        dao.observeByTransaction(transactionId).map { list -> list.map(mapper::toDomain) }.flowOn(dispatcher)

    override fun observeUnpaid(): Flow<List<BillSplit>> =
        dao.observeUnpaid().map { list -> list.map(mapper::toDomain) }.flowOn(dispatcher)

    override fun observePaid(): Flow<List<BillSplit>> =
        dao.observePaid().map { list -> list.map(mapper::toDomain) }.flowOn(dispatcher)

    override suspend fun getByMemoCode(memoCode: String): BillSplit? =
        dao.transact { dao.getByMemoCode(memoCode)?.let(mapper::toDomain) }

    override suspend fun getById(id: Long): BillSplit? =
        dao.transact { dao.getById(id)?.let(mapper::toDomain) }

    override suspend fun upsert(billSplit: BillSplit): Long =
        dao.transact { dao.upsert(mapper.toEntity(billSplit)) }

    override fun observeLedgerEpoch(): Flow<String?> =
        authority.permit.map { it?.epoch }.flowOn(dispatcher)

    override suspend fun createOnce(
        requestId: String,
        expectedEpoch: String,
        transactionId: Long,
        amountsByDebtor: List<Pair<String, Long>>,
    ): Boolean {
        require(requestId.isNotBlank() && amountsByDebtor.isNotEmpty())
        requireKnownDraftEpoch(expectedEpoch)
        require(amountsByDebtor.all { (name, amount) -> name.isNotBlank() && amount > 0L })
        val totalCents = amountsByDebtor.fold(0L) { total, (_, amount) -> Math.addExact(total, amount) }
        val payloadHash = createPayloadHash(amountsByDebtor)
        val lease = requireDraftPermit(expectedEpoch)
        return withContext(dispatcher) {
            authority.transact(lease) {
                // Epoch fence is first; no receipt or numeric parent lookup before it.
                requireDraftControl(expectedEpoch)
                // Mixed shared/local split semantics remain unapproved. Only a
                // visible personal parent can be used in this first-stage adapter.
                val transaction = requireNotNull(database.scopedLedgerDao().getTransaction(null, transactionId))
                require(transaction.type == TransactionType.EXPENSE.name && transaction.deletedAtEpochMs == null)

                val receipt = dao.getCreateReceipt(requestId)
                if (receipt != null) {
                    return@transact receipt.transactionId == transactionId && receipt.payloadHash == payloadHash
                }

                require(totalCents <= transaction.amountCents)

                val createdAt = Clock.System.now().toEpochMilliseconds()
                dao.insertCreateReceipt(BillSplitCreateReceiptEntity(requestId, transactionId, payloadHash))
                dao.insertAll(amountsByDebtor.map { (name, amount) ->
                    BillSplitEntity(
                        transactionId = transactionId,
                        scopeKey = transaction.scopeKey,
                        debtorName = name,
                        amountCents = amount,
                        memoCode = BillSplitEngine.formatMemoCode(transactionId, name),
                        createdAt = createdAt,
                    )
                })
                true
            }
        }
    }

    private fun requireKnownDraftEpoch(expectedEpoch: String) {
        if (expectedEpoch.isBlank()) throw StaleLedgerDraftException()
    }

    private fun requireDraftPermit(expectedEpoch: String): LedgerAuthority.Permit {
        val lease = authority.permit.value
        if (lease == null || lease.epoch != expectedEpoch) throw StaleLedgerDraftException()
        return lease
    }

    private suspend fun requireDraftControl(expectedEpoch: String) {
        val control = database.ledgerControlDao().read() ?: throw StaleLedgerDraftException()
        if (control.phase != "IDLE" || control.restoreId != null || control.epoch != expectedEpoch) {
            throw StaleLedgerDraftException()
        }
    }

    private fun createPayloadHash(amountsByDebtor: List<Pair<String, Long>>): String {
        val payload = JSONArray()
        amountsByDebtor.forEach { (name, amount) -> payload.put(JSONArray().put(name).put(amount)) }
        return MessageDigest.getInstance("SHA-256")
            .digest(payload.toString().encodeToByteArray())
            .toHexString()
    }

    override suspend fun delete(id: Long) = dao.transact {
        if (dao.getById(id)?.reconciliationTxId != null) {
            throw ReconciledTransactionException()
        }
        dao.delete(id)
    }

    override suspend fun markAsPaid(id: Long, paidAt: Instant) {
        dao.transact { check(dao.markAsPaid(id, paidAt.toEpochMilliseconds())==1) }
    }

    override suspend fun settleSplitsAtomically(
        splitIds: List<Long>,
        paidAt: Instant,
    ): Int {
        val distinctIds = splitIds.distinct()
        if (distinctIds.isEmpty()) return 0
        val paidAtMs = paidAt.toEpochMilliseconds()
        return withContext(dispatcher) {
            dao.transact {
                distinctIds.sumOf { id -> dao.markAsPaid(id, paidAtMs) }
            }
        }
    }

    override suspend fun settleSplitsWithReconciliationAtomically(
        splitIds: List<Long>,
        paidAt: Instant,
        incomeTxId: Long?,
    ): BillSplitSettlementResult {
        val distinctIds = splitIds.distinct()
        if (distinctIds.isEmpty()) return BillSplitSettlementResult.NothingSettled
        val paidAtMs = paidAt.toEpochMilliseconds()
        return withContext(dispatcher) {
            if (incomeTxId == null) {
                dao.transact {
                    val updated = distinctIds.sumOf { id -> dao.markAsPaid(id, paidAtMs) }
                    when {
                        updated <= 0 -> BillSplitSettlementResult.NothingSettled
                        updated < distinctIds.size -> BillSplitSettlementResult.Partial(updated, distinctIds.size)
                        else -> BillSplitSettlementResult.Settled(updatedCount = updated, reconciled = false)
                    }
                }
            } else {
                settleReconciledInTransaction(distinctIds, paidAtMs, incomeTxId)
            }
        }
    }

    private suspend fun settleReconciledInTransaction(
        distinctIds: List<Long>,
        paidAtMs: Long,
        incomeTxId: Long,
    ): BillSplitSettlementResult = try {
        dao.transact {
            val incomeTx = database.scopedLedgerDao().getTransaction(null,incomeTxId)
                ?: return@transact BillSplitSettlementResult.InvalidIncomeTransaction
            if (!isEligibleReconciliationIncome(incomeTx)) {
                return@transact BillSplitSettlementResult.InvalidIncomeTransaction
            }

            if (dao.isIncomeAlreadyUsed(incomeTxId)) {
                return@transact BillSplitSettlementResult.IncomeAlreadyUsed
            }

            val splits = distinctIds.mapNotNull { id -> dao.getById(id) }
            val unpaidSplits = splits.filter { !it.isPaid }
            if (unpaidSplits.isEmpty()) {
                return@transact BillSplitSettlementResult.NothingSettled
            }
            if (unpaidSplits.size != distinctIds.size) {
                return@transact BillSplitSettlementResult.PartialConflict
            }

            val incomeWallet = database.scopedLedgerDao().getWallet(null,incomeTx.walletId) ?: return@transact (
                BillSplitSettlementResult.InvalidIncomeTransaction
                )
            if (!isLocalReconciliation(incomeTx, incomeWallet)) {
                return@transact BillSplitSettlementResult.SharedWalletUnsupported
            }
            for (split in unpaidSplits) {
                val parentTx = database.scopedLedgerDao().getTransaction(null,split.transactionId)
                    ?: return@transact BillSplitSettlementResult.InvalidIncomeTransaction
                val parentWallet = database.scopedLedgerDao().getWallet(null,parentTx.walletId)
                    ?: return@transact BillSplitSettlementResult.InvalidIncomeTransaction
                if (!isEligibleReconciliationParent(parentTx, parentWallet, incomeWallet)) {
                    return@transact BillSplitSettlementResult.InvalidIncomeTransaction
                }
                if (!isLocalReconciliation(parentTx, parentWallet)) {
                    return@transact BillSplitSettlementResult.SharedWalletUnsupported
                }
            }

            val expectedCents = unpaidSplits.fold(0L) { acc, split ->
                Math.addExact(acc, split.amountCents)
            }
            if (incomeTx.amountCents != expectedCents) {
                return@transact BillSplitSettlementResult.AmountMismatch(
                    expectedCents = expectedCents,
                    actualCents = incomeTx.amountCents,
                )
            }

            var updatedCount = 0
            for (id in distinctIds) {
                updatedCount += dao.markAsPaidWithReconciliation(id, paidAtMs, incomeTxId)
            }
            if (updatedCount != distinctIds.size) {
                throw ReconciliationRollbackException()
            }
            BillSplitSettlementResult.Settled(updatedCount = updatedCount, reconciled = true)
        }
    } catch (_: ReconciliationRollbackException) {
        BillSplitSettlementResult.PartialConflict
    }

    override suspend fun markSplitsPaidAtomically(
        splitIds: List<Long>,
        paidAt: Instant,
        onMarkedPaid: suspend () -> Long,
    ): Long? {
        val distinctIds = splitIds.distinct()
        if (distinctIds.isEmpty()) return null
        val paidAtMs = paidAt.toEpochMilliseconds()
        return try {
            dao.transact {
                var updatedCount = 0
                for (id in distinctIds) {
                    updatedCount += dao.markAsPaid(id, paidAtMs)
                }
                if (updatedCount != distinctIds.size) {
                    throw SplitAlreadyPaidException()
                }
                val linked = onMarkedPaid()
                checkNotNull(database.scopedLedgerDao().getTransaction(null,linked)) { "Settlement requires local income" }
                linked
            }
        } catch (_: SplitAlreadyPaidException) {
            null
        }
    }

    private fun isLocalReconciliation(tx: TransactionEntity, wallet: WalletEntity): Boolean {
        val localWallet = !wallet.isShared && wallet.remoteId.isNullOrBlank() &&
            wallet.syncStatus == SyncStatus.LOCAL_ONLY.name
        val localTransaction = tx.remoteId.isNullOrBlank() && tx.syncStatus == SyncStatus.LOCAL_ONLY.name &&
            tx.deletedAtEpochMs == null
        return localWallet && localTransaction
    }

    private suspend fun isEligibleReconciliationParent(
        tx: TransactionEntity, wallet: WalletEntity, incomeWallet: WalletEntity,
    ): Boolean {
        if (wallet.currencyCode != incomeWallet.currencyCode || tx.type != TransactionType.EXPENSE.name || isTransfer(tx)) {
            return false
        }
        return !database.scopedLedgerDao().hasDebtPaymentLink(tx.id)
    }

    private fun isEligibleReconciliationIncome(tx: TransactionEntity): Boolean =
        tx.type == TransactionType.INCOME.name && !isTransfer(tx) && tx.deletedAtEpochMs == null

    private fun isTransfer(tx: TransactionEntity): Boolean =
        tx.isInternalTransfer || tx.transferGroupId != null

    private class SplitAlreadyPaidException : Exception()
    private class ReconciliationRollbackException : Exception()
}
