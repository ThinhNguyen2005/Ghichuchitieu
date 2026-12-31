package com.notepay.data.repository

import androidx.room.withTransaction
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.dao.BillSplitDao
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
    private val dao: BillSplitDao,
    private val mapper: BillSplitMapper,
    private val database: NotePayDatabase,
    @param:IoDispatcher private val dispatcher: CoroutineDispatcher,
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
        dao.getByMemoCode(memoCode)?.let(mapper::toDomain)

    override suspend fun getById(id: Long): BillSplit? =
        dao.getById(id)?.let(mapper::toDomain)

    override suspend fun upsert(billSplit: BillSplit): Long =
        dao.upsert(mapper.toEntity(billSplit))

    override suspend fun createOnce(
        requestId: String,
        transactionId: Long,
        amountsByDebtor: List<Pair<String, Long>>,
    ): Boolean {
        require(requestId.isNotBlank() && amountsByDebtor.isNotEmpty())
        require(amountsByDebtor.all { (name, amount) -> name.isNotBlank() && amount > 0L })
        val totalCents = amountsByDebtor.fold(0L) { total, (_, amount) -> Math.addExact(total, amount) }
        val payloadHash = createPayloadHash(amountsByDebtor)
        return withContext(dispatcher) {
            database.withTransaction {
                // A matching receipt prevents duplicate writes, but cannot confirm a
                // split against a transaction that was deleted or is no longer an expense.
                val transaction = requireNotNull(database.transactionDao().getById(transactionId))
                require(transaction.type == TransactionType.EXPENSE.name && transaction.deletedAtEpochMs == null)

                val receipt = dao.getCreateReceipt(requestId)
                if (receipt != null) {
                    return@withTransaction receipt.transactionId == transactionId && receipt.payloadHash == payloadHash
                }

                require(totalCents <= transaction.amountCents)

                val createdAt = Clock.System.now().toEpochMilliseconds()
                dao.insertCreateReceipt(BillSplitCreateReceiptEntity(requestId, transactionId, payloadHash))
                dao.insertAll(amountsByDebtor.map { (name, amount) ->
                    BillSplitEntity(
                        transactionId = transactionId,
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

    private fun createPayloadHash(amountsByDebtor: List<Pair<String, Long>>): String {
        val payload = JSONArray()
        amountsByDebtor.forEach { (name, amount) -> payload.put(JSONArray().put(name).put(amount)) }
        return MessageDigest.getInstance("SHA-256")
            .digest(payload.toString().encodeToByteArray())
            .toHexString()
    }

    override suspend fun delete(id: Long) = database.withTransaction {
        if (dao.getById(id)?.reconciliationTxId != null) {
            throw ReconciledTransactionException()
        }
        dao.delete(id)
    }

    override suspend fun markAsPaid(id: Long, paidAt: Instant) {
        dao.markAsPaid(id, paidAt.toEpochMilliseconds())
    }

    override suspend fun settleSplitsAtomically(
        splitIds: List<Long>,
        paidAt: Instant,
    ): Int {
        val distinctIds = splitIds.distinct()
        if (distinctIds.isEmpty()) return 0
        val paidAtMs = paidAt.toEpochMilliseconds()
        return withContext(dispatcher) {
            database.withTransaction {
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
                database.withTransaction {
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
        database.withTransaction {
            val incomeTx = database.transactionDao().getById(incomeTxId)
                ?: return@withTransaction BillSplitSettlementResult.InvalidIncomeTransaction
            if (!isEligibleReconciliationIncome(incomeTx)) {
                return@withTransaction BillSplitSettlementResult.InvalidIncomeTransaction
            }

            if (dao.countByReconciliationTxId(incomeTxId) > 0) {
                return@withTransaction BillSplitSettlementResult.IncomeAlreadyUsed
            }

            val splits = distinctIds.mapNotNull { id -> dao.getById(id) }
            val unpaidSplits = splits.filter { !it.isPaid }
            if (unpaidSplits.isEmpty()) {
                return@withTransaction BillSplitSettlementResult.NothingSettled
            }
            if (unpaidSplits.size != distinctIds.size) {
                return@withTransaction BillSplitSettlementResult.PartialConflict
            }

            val incomeWallet = database.walletDao().getById(incomeTx.walletId) ?: return@withTransaction (
                BillSplitSettlementResult.InvalidIncomeTransaction
                )
            if (!isLocalReconciliation(incomeTx, incomeWallet)) {
                return@withTransaction BillSplitSettlementResult.SharedWalletUnsupported
            }
            for (split in unpaidSplits) {
                val parentTx = database.transactionDao().getById(split.transactionId)
                val parentWallet = parentTx?.let { database.walletDao().getById(it.walletId) }
                if (parentTx == null || parentWallet == null || parentWallet.currencyCode != incomeWallet.currencyCode) {
                    return@withTransaction BillSplitSettlementResult.InvalidIncomeTransaction
                }
                if (parentTx.type != TransactionType.EXPENSE.name || parentTx.isInternalTransfer ||
                    parentTx.transferGroupId != null
                ) {
                    return@withTransaction BillSplitSettlementResult.InvalidIncomeTransaction
                }
                if (!isLocalReconciliation(parentTx, parentWallet)) {
                    return@withTransaction BillSplitSettlementResult.SharedWalletUnsupported
                }
            }

            val expectedCents = unpaidSplits.fold(0L) { acc, split ->
                Math.addExact(acc, split.amountCents)
            }
            if (incomeTx.amountCents != expectedCents) {
                return@withTransaction BillSplitSettlementResult.AmountMismatch(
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
            database.withTransaction {
                var updatedCount = 0
                for (id in distinctIds) {
                    updatedCount += dao.markAsPaid(id, paidAtMs)
                }
                if (updatedCount != distinctIds.size) {
                    throw SplitAlreadyPaidException()
                }
                onMarkedPaid()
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

    private fun isEligibleReconciliationIncome(tx: TransactionEntity): Boolean =
        tx.type == TransactionType.INCOME.name && !isTransfer(tx) && tx.deletedAtEpochMs == null

    private fun isTransfer(tx: TransactionEntity): Boolean =
        tx.isInternalTransfer || tx.transferGroupId != null

    private class SplitAlreadyPaidException : Exception()
    private class ReconciliationRollbackException : Exception()
}
