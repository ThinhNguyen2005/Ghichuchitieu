package com.notepay.core.designsystem.theme

import com.notepay.core.designsystem.component.button.SeasonalAccent
import kotlinx.datetime.LocalDate
import kotlinx.datetime.Month
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock

/**
 * Vietnamese cultural & seasonal calendar powering automatic [SeasonalAccent] overlays.
 * Lunar holidays (Tết Nguyên Đán, Trung Thu) use verified solar windows for 2026–2030.
 *
 * Ordering matters: [NEW_YEAR] is checked before [WINTER_HOLIDAYS] because Dec 31 – Jan 1 overlaps.
 */
enum class SeasonalEvent(
    val accent: SeasonalAccent,
    private val fixedStartMonthDay: Pair<Int, Int>? = null,
    private val fixedEndMonthDay: Pair<Int, Int>? = null,
    private val lunarRanges: List<ClosedRange<LocalDate>> = emptyList(),
) {
    NEW_YEAR(
        accent = SeasonalAccent.SnowCap,
        fixedStartMonthDay = 12 to 31,
        fixedEndMonthDay = 1 to 1,
    ),
    TET(
        accent = SeasonalAccent.Blossom,
        // 29 Tết (Giao thừa) through Mùng 5 Tết (verified Vietnam GMT+7 solar dates 2026–2030)
        lunarRanges = listOf(
            LocalDate(2026, Month.FEBRUARY, 16)..LocalDate(2026, Month.FEBRUARY, 21),
            LocalDate(2027, Month.FEBRUARY, 5)..LocalDate(2027, Month.FEBRUARY, 10),
            LocalDate(2028, Month.JANUARY, 25)..LocalDate(2028, Month.JANUARY, 30),
            LocalDate(2029, Month.FEBRUARY, 12)..LocalDate(2029, Month.FEBRUARY, 17),
            LocalDate(2030, Month.FEBRUARY, 1)..LocalDate(2030, Month.FEBRUARY, 6),
        ),
    ),
    MID_AUTUMN(
        accent = SeasonalAccent.Lantern,
        // 13/8 through 16/8 lunar (verified Vietnam GMT+7 solar dates 2026–2030)
        lunarRanges = listOf(
            LocalDate(2026, Month.SEPTEMBER, 23)..LocalDate(2026, Month.SEPTEMBER, 26),
            LocalDate(2027, Month.SEPTEMBER, 13)..LocalDate(2027, Month.SEPTEMBER, 16),
            LocalDate(2028, Month.OCTOBER, 1)..LocalDate(2028, Month.OCTOBER, 4),
            LocalDate(2029, Month.SEPTEMBER, 20)..LocalDate(2029, Month.SEPTEMBER, 23),
            LocalDate(2030, Month.SEPTEMBER, 10)..LocalDate(2030, Month.SEPTEMBER, 13),
        ),
    ),
    WINTER_HOLIDAYS(
        accent = SeasonalAccent.SnowCap,
        fixedStartMonthDay = 12 to 20,
        fixedEndMonthDay = 1 to 7,
    );

    fun matches(date: LocalDate): Boolean {
        val start = fixedStartMonthDay
        val end = fixedEndMonthDay
        if (start != null && end != null) {
            val md = date.month.number * 100 + date.day
            val startMd = start.first * 100 + start.second
            val endMd = end.first * 100 + end.second
            return if (startMd <= endMd) md in startMd..endMd else md >= startMd || md <= endMd
        }
        return lunarRanges.any { date in it }
    }

    companion object {
        fun on(date: LocalDate = currentLocalDate()): SeasonalEvent? =
            entries.firstOrNull { it.matches(date) }

        fun currentLocalDate(): LocalDate =
            Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).date
    }
}

/**
 * Resolves the active [SeasonalAccent] while honoring user preference ([enabled]).
 */
fun SeasonalEvent?.resolveAccent(enabled: Boolean): SeasonalAccent =
    if (enabled && this != null) accent else SeasonalAccent.None
