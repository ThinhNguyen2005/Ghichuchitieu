package com.notepay.feature.stats.main

import com.notepay.domain.model.Transaction
import com.notepay.domain.repository.TransactionRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

internal data class StatsQuerySnapshot(
    val key: StatsQueryKey,
    val transactions: List<Transaction>?,
)

@OptIn(ExperimentalCoroutinesApi::class)
internal fun observeStatsQuerySnapshots(
    keys: Flow<StatsQueryKey>,
    repo: TransactionRepository,
): Flow<StatsQuerySnapshot> = keys.distinctUntilChanged().flatMapLatest { query ->
    val range = query.range
    val rows = if (range == null) repo.observeAll() else repo.observeByRange(range.first, range.second)
    rows.map { StatsQuerySnapshot(query, it) }
        .onStart { emit(StatsQuerySnapshot(query, transactions = null)) }
}
