package com.notepay.core.platform

import com.google.common.truth.Truth.assertThat
import com.notepay.core.designsystem.theme.SeasonalEvent
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SeasonalDateObserverTest {
    private val vietnam = TimeZone.of("Asia/Ho_Chi_Minh")

    @Test
    fun midnightTransitionsAcrossVietnamSeasonBoundaries() = runTest {
        val cases = listOf(
            Triple("2026-12-19T16:59:59Z", "2026-12-19", "2026-12-20"),
            Triple("2026-12-31T16:59:59Z", "2026-12-31", "2027-01-01"),
            Triple("2027-01-07T16:59:59Z", "2027-01-07", "2027-01-08"),
        )
        for ((instant, before, after) in cases) {
            val clock = SchedulerClock(testScheduler, Instant.parse(instant))
            val seen = mutableListOf<LocalDate>()
            val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                observeSeasonalDates(flowOf(Unit), clock, vietnam).collect { seen += it }
            }
            runCurrent()
            assertThat(seen).containsExactly(LocalDate.parse(before))
            advanceTimeBy(1_000)
            runCurrent()
            assertThat(seen).containsExactly(LocalDate.parse(before), LocalDate.parse(after)).inOrder()
            job.cancelAndJoin()
        }
    }

    @Test
    fun backwardsClockChangeRearmsEvenIfDateIsUnchanged() = runTest {
        val clock = SchedulerClock(testScheduler, Instant.parse("2026-12-19T16:59:59Z"))
        val seen = mutableListOf<LocalDate>()
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            observeSeasonalDates(flowOf(Unit), clock, vietnam).collect { seen += it }
        }
        runCurrent()
        clock.correctionMs = -3_600_000
        advanceTimeBy(1_000)
        runCurrent()
        assertThat(seen).containsExactly(LocalDate.parse("2026-12-19"))
        advanceTimeBy(3_600_000)
        runCurrent()
        assertThat(seen.last()).isEqualTo(LocalDate.parse("2026-12-20"))
        job.cancelAndJoin()
    }

    @Test
    fun manualTimeRefreshUsesFixedVietnamZoneAndResamplesAfterRecollect() = runTest {
        val clock = SchedulerClock(testScheduler, Instant.parse("2026-12-19T17:01:00Z"))
        val refreshes = MutableSharedFlow<Unit>(replay = 1)
        refreshes.emit(Unit)
        val seen = mutableListOf<LocalDate>()
        fun start() = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            observeSeasonalDates(refreshes, clock, vietnam).collect { seen += it }
        }
        val first = start()
        runCurrent()
        assertThat(seen.last()).isEqualTo(LocalDate.parse("2026-12-20"))
        clock.correctionMs = -7_200_000
        refreshes.emit(Unit)
        runCurrent()
        assertThat(seen.last()).isEqualTo(LocalDate.parse("2026-12-19"))
        first.cancelAndJoin()

        val readCount = clock.readCount
        advanceTimeBy(2 * 86_400_000L)
        runCurrent()
        assertThat(clock.readCount).isEqualTo(readCount)
        val resumed = start()
        runCurrent()
        assertThat(seen.last()).isEqualTo(LocalDate.parse("2026-12-21"))
        resumed.cancelAndJoin()
    }

    @Test
    fun injectedZoneCanTestDifferentCivilDateAnd2031Fallback() = runTest {
        val clock = SchedulerClock(testScheduler, Instant.parse("2026-12-19T17:01:00Z"))
        val seen = mutableListOf<LocalDate>()
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            observeSeasonalDates(flowOf(Unit), clock, TimeZone.of("America/Los_Angeles")).collect { seen += it }
        }
        runCurrent()
        assertThat(seen.last()).isEqualTo(LocalDate.parse("2026-12-19"))
        assertThat(SeasonalEvent.on(LocalDate.parse("2031-02-01"))).isNull()
        assertThat(SeasonalEvent.on(LocalDate.parse("2031-09-10"))).isNull()
        assertThat(SeasonalEvent.on(LocalDate.parse("2031-12-25"))).isEqualTo(SeasonalEvent.WINTER_HOLIDAYS)
        job.cancelAndJoin()
    }

    private class SchedulerClock(
        private val scheduler: TestCoroutineScheduler,
        private val initial: Instant,
    ) : Clock {
        private val offset = scheduler.currentTime
        var correctionMs = 0L
        var readCount = 0
            private set

        override fun now(): Instant {
            readCount++
            return Instant.fromEpochMilliseconds(
                initial.toEpochMilliseconds() + scheduler.currentTime - offset + correctionMs,
            )
        }
    }
}
