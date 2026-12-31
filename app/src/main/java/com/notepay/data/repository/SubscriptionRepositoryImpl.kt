package com.notepay.data.repository

import com.notepay.data.local.dao.SubscriptionDao
import com.notepay.data.local.LedgerAuthority
import com.notepay.data.mapper.SubscriptionMapper
import com.notepay.domain.model.Subscription
import com.notepay.domain.repository.SubscriptionRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.transform
import kotlin.time.Instant
import javax.inject.Inject

class SubscriptionRepositoryImpl @Inject constructor(
    private val dao: SubscriptionDao,
    private val mapper: SubscriptionMapper,
    private val authority: LedgerAuthority,
) : SubscriptionRepository {

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observe(source: () -> Flow<List<com.notepay.data.local.entity.SubscriptionEntity>>): Flow<List<Subscription>> =
        authority.permit.flatMapLatest { permit ->
            if (permit == null) flowOf(emptyList()) else source().transform { rows ->
                if (authority.permit.value === permit) emit(rows.map(mapper::toDomain))
            }
        }

    override fun observeAll(): Flow<List<Subscription>> = observe(dao::observeAll)

    override fun observeUpcoming(beforeDate: Instant): Flow<List<Subscription>> =
        observe { dao.observeUpcoming(beforeDate.toEpochMilliseconds()) }

    private suspend fun <T> transact(action: suspend () -> T): T =
        authority.transact(checkNotNull(authority.permit.value) { "Ledger unavailable" }, action)

    override suspend fun upsert(subscription: Subscription): Long = transact {
        val row=mapper.toEntity(subscription)
        if (row.id!=0L) checkNotNull(dao.getById(row.id)) { "Subscription unavailable" }
        dao.upsert(row)
    }

    override suspend fun getById(id: Long): Subscription? = transact { dao.getById(id)?.let(mapper::toDomain) }

    override suspend fun delete(id: Long) = transact {
        checkNotNull(dao.getById(id))
        dao.delete(id)
    }

    override suspend fun updateNextDueDate(id: Long, newDueDate: Instant) = transact {
        checkNotNull(dao.getById(id))
        dao.updateNextDueDate(id,newDueDate.toEpochMilliseconds())
    }
}
