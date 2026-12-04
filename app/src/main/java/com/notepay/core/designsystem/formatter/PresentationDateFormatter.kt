package com.notepay.core.designsystem.formatter

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.time.Instant
import kotlin.time.toKotlinInstant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime

/** Shared date/time output for presentation-only surfaces. */
object PresentationDateFormatter {
    fun formatDate(
        instant: Instant?,
        timeZone: TimeZone = TimeZone.currentSystemDefault(),
    ): String {
        if (instant == null) return ""
        val localDateTime = instant.toLocalDateTime(timeZone)
        return String.format(
            Locale.US,
            "%02d/%02d/%d",
            localDateTime.day,
            localDateTime.month.number,
            localDateTime.year,
        )
    }

    fun formatDayMonth(
        instant: Instant?,
        timeZone: TimeZone = TimeZone.currentSystemDefault(),
    ): String {
        if (instant == null) return ""
        val localDateTime = instant.toLocalDateTime(timeZone)
        return String.format(
            Locale.US,
            "%02d/%02d",
            localDateTime.day,
            localDateTime.month.number,
        )
    }

    fun formatDayMonthTime(
        instant: Instant,
        timeZone: TimeZone = TimeZone.currentSystemDefault(),
    ): String {
        val localDateTime = instant.toLocalDateTime(timeZone)
        return String.format(
            Locale.US,
            "%02d/%02d %02d:%02d",
            localDateTime.day,
            localDateTime.month.number,
            localDateTime.hour,
            localDateTime.minute,
        )
    }

    /**
     * Parses RFC-1123 or ISO-8601 exchange-rate timestamps into local `dd/MM HH:mm` format,
     * falling back to the raw value if unparseable.
     */
    fun formatExchangeRateTimestamp(
        rawUtc: String?,
        timeZone: TimeZone = TimeZone.currentSystemDefault(),
    ): String? {
        val trimmed = rawUtc?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val instant = parseUtcTimestamp(trimmed) ?: return trimmed
        return formatDayMonthTime(instant, timeZone)
    }

    private fun parseUtcTimestamp(raw: String): Instant? {
        runCatching { return Instant.parse(raw) }
        return runCatching {
            ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME)
                .toInstant()
                .toKotlinInstant()
        }.getOrNull()
    }
}
