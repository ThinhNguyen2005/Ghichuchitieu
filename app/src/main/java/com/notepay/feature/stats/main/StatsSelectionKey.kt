package com.notepay.feature.stats.main

import com.notepay.domain.analytics.StatsPeriod
import kotlinx.datetime.LocalDate

/** Request identities are process-local: equality of a previous range is not proof of freshness. */
internal data class StatsQueryKey(
    val range: Pair<Long, Long>?,
    val generation: Long = 0,
)

/** Recalculations of a different period can reuse one unchanged bounded query. */
internal data class StatsSelectionKey(
    val period: StatsPeriod,
    val anchorToday: LocalDate,
    val query: StatsQueryKey,
    val generation: Long = 0,
) {
    fun advance(period: StatsPeriod, anchorToday: LocalDate, range: Pair<Long, Long>?): StatsSelectionKey {
        val nextQuery = if (range == query.range) query else StatsQueryKey(range, query.generation + 1)
        if (period == this.period && anchorToday == this.anchorToday && nextQuery == query) return this
        return StatsSelectionKey(period, anchorToday, nextQuery, generation + 1)
    }
}
