package com.notepay.core.designsystem.theme

import com.google.common.truth.Truth.assertThat
import com.notepay.core.designsystem.component.button.SeasonalAccent
import kotlinx.datetime.LocalDate
import kotlinx.datetime.Month
import org.junit.Test

class SeasonalEventTest {

    @Test
    fun `on returns expected winter and new year events with new year precedence`() {
        assertThat(SeasonalEvent.on(LocalDate(2026, Month.DECEMBER, 19))).isNull()
        assertThat(SeasonalEvent.on(LocalDate(2026, Month.DECEMBER, 20))).isEqualTo(SeasonalEvent.WINTER_HOLIDAYS)
        assertThat(SeasonalEvent.on(LocalDate(2026, Month.DECEMBER, 30))).isEqualTo(SeasonalEvent.WINTER_HOLIDAYS)
        assertThat(SeasonalEvent.on(LocalDate(2026, Month.DECEMBER, 31))).isEqualTo(SeasonalEvent.NEW_YEAR)
        assertThat(SeasonalEvent.on(LocalDate(2027, Month.JANUARY, 1))).isEqualTo(SeasonalEvent.NEW_YEAR)
        assertThat(SeasonalEvent.on(LocalDate(2027, Month.JANUARY, 2))).isEqualTo(SeasonalEvent.WINTER_HOLIDAYS)
        assertThat(SeasonalEvent.on(LocalDate(2027, Month.JANUARY, 7))).isEqualTo(SeasonalEvent.WINTER_HOLIDAYS)
        assertThat(SeasonalEvent.on(LocalDate(2027, Month.JANUARY, 8))).isNull()
    }

    @Test
    fun `on matches verified Vietnamese Tet solar dates from 2026 to 2030`() {
        val tetDays = listOf(
            LocalDate(2026, Month.FEBRUARY, 17),
            LocalDate(2027, Month.FEBRUARY, 6),
            LocalDate(2028, Month.JANUARY, 26),
            LocalDate(2029, Month.FEBRUARY, 13),
            LocalDate(2030, Month.FEBRUARY, 2),
        )
        tetDays.forEach { day ->
            assertThat(SeasonalEvent.on(day)).isEqualTo(SeasonalEvent.TET)
            assertThat(SeasonalEvent.on(day).resolveAccent(enabled = true)).isEqualTo(SeasonalAccent.Blossom)
        }
    }

    @Test
    fun `on matches verified Vietnamese Mid-Autumn solar dates from 2026 to 2030`() {
        val midAutumnDays = listOf(
            LocalDate(2026, Month.SEPTEMBER, 25),
            LocalDate(2027, Month.SEPTEMBER, 15),
            LocalDate(2028, Month.OCTOBER, 3),
            LocalDate(2029, Month.SEPTEMBER, 22),
            LocalDate(2030, Month.SEPTEMBER, 12),
        )
        midAutumnDays.forEach { day ->
            assertThat(SeasonalEvent.on(day)).isEqualTo(SeasonalEvent.MID_AUTUMN)
            assertThat(SeasonalEvent.on(day).resolveAccent(enabled = true)).isEqualTo(SeasonalAccent.Lantern)
        }
    }

    @Test
    fun `resolveAccent honors disabled user preference and ordinary days`() {
        assertThat(SeasonalEvent.WINTER_HOLIDAYS.resolveAccent(enabled = false)).isEqualTo(SeasonalAccent.None)
        assertThat(SeasonalEvent.TET.resolveAccent(enabled = false)).isEqualTo(SeasonalAccent.None)
        assertThat((null as SeasonalEvent?).resolveAccent(enabled = true)).isEqualTo(SeasonalAccent.None)
    }
}
