package com.notepay.feature.stats.main

import com.notepay.domain.analytics.StatsRange
import com.notepay.domain.analytics.periodFor
import kotlinx.datetime.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Test

class StatsSelectionKeyTest {
    private val today = LocalDate(2026, 9, 15)
    private val month = periodFor(today, StatsRange.MONTH)
    private val bounded = 10L to Long.MAX_VALUE

    @Test
    fun returningToSameRangeCannotAdoptOldQueryOrCalculation() {
        val first = StatsSelectionKey(month, today, StatsQueryKey(bounded))
        val all = first.advance(periodFor(today, StatsRange.ALL), today, null)
        val returned = all.advance(month, today, bounded)
        assertEquals(first.period, returned.period)
        assertEquals(first.query.range, returned.query.range)
        assertNotEquals(first.query, returned.query)
        assertEquals(2L, returned.query.generation)
        assertEquals(2L, returned.generation)
    }

    @Test
    fun sameRangeReusesQueryForNewPeriodOrDayButNotOldCalculation() {
        val first = StatsSelectionKey(month, today, StatsQueryKey(bounded))
        val week = first.advance(periodFor(today, StatsRange.WEEK), today, bounded)
        val nextDay = LocalDate(2026, 9, 16)
        val later = week.advance(week.period, nextDay, bounded)
        assertSame(first.query, week.query)
        assertSame(week.query, later.query)
        assertEquals(2L, later.generation)
        assertSame(later, later.advance(later.period, nextDay, bounded))
    }
}
