package com.notepay.data.repository

import androidx.room.withTransaction
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.dao.BillSplitDao
import com.notepay.data.mapper.BillSplitMapper
import com.notepay.di.IoDispatcher
import com.notepay.domain.model.BillSplit
import com.notepay.domain.repository.BillSplitRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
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

    override suspend fun upsertAll(billSplits: List<BillSplit>) =
        dao.upsertAll(billSplits.map(mapper::toEntity))

    override suspend fun delete(id: Long) =
        dao.delete(id)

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

    private class SplitAlreadyPaidException : Exception()
}
