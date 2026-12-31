package com.notepay.core.platform

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import kotlin.time.Clock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.plus
import kotlinx.datetime.toLocalDateTime

// Seasonal events follow Vietnam's civil calendar even if the device is travelling.
private val VietnamTimeZone = TimeZone.of("Asia/Ho_Chi_Minh")

/** Collect only while the activity is STARTED. The receiver and midnight delay are cancellable. */
internal fun observeSeasonalDates(context: Context): Flow<LocalDate> {
    val appContext = context.applicationContext
    val refreshes = callbackFlow {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                trySend(Unit)
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_DATE_CHANGED)
        }
        ContextCompat.registerReceiver(appContext, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        trySend(Unit)
        awaitClose { appContext.unregisterReceiver(receiver) }
    }
    return observeSeasonalDates(refreshes, Clock.System, VietnamTimeZone)
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun observeSeasonalDates(
    refreshes: Flow<Unit>,
    clock: Clock,
    zone: TimeZone,
): Flow<LocalDate> = refreshes.flatMapLatest {
    flow {
        while (currentCoroutineContext().isActive) {
            val now = clock.now()
            val date = now.toLocalDateTime(zone).date
            emit(date)
            val nextMidnight = date.plus(1, DateTimeUnit.DAY).atStartOfDayIn(zone)
            delay((nextMidnight.toEpochMilliseconds() - now.toEpochMilliseconds()).coerceAtLeast(1L))
        }
    }
}.distinctUntilChanged()
