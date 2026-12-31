package com.notepay.domain.repository

import com.notepay.domain.model.BillSplit
import com.notepay.domain.model.BillSplitSettlementResult
import kotlinx.coroutines.flow.Flow
import kotlin.time.Instant

interface BillSplitRepository {
    fun observeAll(): Flow<List<BillSplit>>
    fun observeByTransaction(transactionId: Long): Flow<List<BillSplit>>
    fun observeUnpaid(): Flow<List<BillSplit>>
    fun observePaid(): Flow<List<BillSplit>>
    suspend fun getByMemoCode(memoCode: String): BillSplit?
    suspend fun getById(id: Long): BillSplit?
    suspend fun upsert(billSplit: BillSplit): Long
    /** Epoch is null while restore is pending or storage is unavailable. */
    fun observeLedgerEpoch(): Flow<String?>
    /**
     * Save one draft as a group. Replaying the same request and data is a success without writes.
     * Returns false when a committed request ID is reused for different data.
     */
    suspend fun createOnce(
        requestId: String,
        expectedEpoch: String,
        transactionId: Long,
        amountsByDebtor: List<Pair<String, Long>>,
    ): Boolean
    suspend fun delete(id: Long)
    suspend fun markAsPaid(id: Long, paidAt: Instant)
    suspend fun settleSplitsAtomically(
        splitIds: List<Long>,
        paidAt: Instant,
    ): Int
    suspend fun settleSplitsWithReconciliationAtomically(
        splitIds: List<Long>,
        paidAt: Instant,
        incomeTxId: Long?,
    ): BillSplitSettlementResult
    suspend fun markSplitsPaidAtomically(
        splitIds: List<Long>,
        paidAt: Instant,
        onMarkedPaid: suspend () -> Long,
    ): Long?
}
