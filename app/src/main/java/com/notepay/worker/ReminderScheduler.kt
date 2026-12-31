package com.notepay.worker

import android.content.Context
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Operation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import com.notepay.core.common.AppLogger
import java.util.Calendar
import java.util.concurrent.TimeUnit

/**
 * Tiện ích lên lịch và hủy lịch chạy thông báo nhắc nhở hàng ngày qua WorkManager.
 */
object ReminderScheduler {

    /**
     * Lên lịch chạy Periodic Worker mỗi ngày vào giờ [targetHour]:[targetMinute].
     */
    fun scheduleDailyReminder(
        context: Context,
        targetHour: Int = 20,
        targetMinute: Int = 30
    ) {
        try {
            scheduleDailyOperation(context, targetHour, targetMinute)
        } catch (_: Exception) {
            AppLogger.w("ReminderScheduler", "Failed to schedule daily reminder")
        }
    }

    /**
     * Hủy lịch chạy thông báo nhắc nhở hàng ngày.
     */
    fun cancelDailyReminder(context: Context) {
        try {
            cancelDailyOperation(context)
        } catch (_: Exception) {
            AppLogger.w("ReminderScheduler", "Failed to cancel daily reminder")
        }
    }

    /**
     * Lên lịch chạy Periodic Worker tổng kết tài chính tuần vào tối Chủ Nhật lúc [targetHour]:[targetMinute].
     */
    fun scheduleWeeklyDigest(
        context: Context,
        targetHour: Int = 20,
        targetMinute: Int = 0,
    ) {
        try {
            scheduleWeeklyOperation(context, targetHour, targetMinute)
        } catch (_: Exception) {
            AppLogger.w("ReminderScheduler", "Failed to schedule weekly digest")
        }
    }

    /**
     * Hủy lịch chạy thông báo tổng kết tài chính tuần.
     */
    fun cancelWeeklyDigest(context: Context) {
        try {
            cancelWeeklyOperation(context)
        } catch (_: Exception) {
            AppLogger.w("ReminderScheduler", "Failed to cancel weekly digest")
        }
    }
    // The restore-specific path waits for WorkManager's persisted operation acknowledgement.
    // Ordinary callers keep their previous best-effort wrappers.
    internal suspend fun reconcileForRestore(
        context: Context,
        dailyEnabled: Boolean?,
        hour: Int,
        minute: Int,
        weeklyEnabled: Boolean?,
    ) = runInterruptible(Dispatchers.IO) {
        dailyEnabled?.let {
            val operation = if (it) scheduleDailyOperation(context, hour, minute) else cancelDailyOperation(context)
            operation.result.get(10, TimeUnit.SECONDS)
        }
        weeklyEnabled?.let {
            val operation = if (it) scheduleWeeklyOperation(context, 20, 0) else cancelWeeklyOperation(context)
            operation.result.get(10, TimeUnit.SECONDS)
        }
        Unit
    }

    private fun cancelDailyOperation(context: Context): Operation =
        WorkManager.getInstance(context).cancelUniqueWork(DailyReminderWorker.WORK_NAME)

    private fun cancelWeeklyOperation(context: Context): Operation =
        WorkManager.getInstance(context).cancelUniqueWork(WeeklyDigestWorker.WORK_NAME)

    private fun scheduleDailyOperation(context: Context, targetHour: Int, targetMinute: Int): Operation {
        val now = Calendar.getInstance()
        val target = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, targetHour)
            set(Calendar.MINUTE, targetMinute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (before(now)) {
                add(Calendar.DAY_OF_YEAR, 1)
            }
        }

        val initialDelayMillis = target.timeInMillis - now.timeInMillis

        val workRequest = PeriodicWorkRequestBuilder<DailyReminderWorker>(24, TimeUnit.HOURS)
            .setInitialDelay(initialDelayMillis, TimeUnit.MILLISECONDS)
            .build()

        return WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            DailyReminderWorker.WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            workRequest
        )
    }

    private fun scheduleWeeklyOperation(context: Context, targetHour: Int, targetMinute: Int): Operation {
        val now = Calendar.getInstance()
        val target = Calendar.getInstance().apply {
            set(Calendar.DAY_OF_WEEK, Calendar.SUNDAY)
            set(Calendar.HOUR_OF_DAY, targetHour)
            set(Calendar.MINUTE, targetMinute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (before(now)) {
                add(Calendar.WEEK_OF_YEAR, 1)
            }
        }

        val initialDelayMillis = target.timeInMillis - now.timeInMillis

        val workRequest = PeriodicWorkRequestBuilder<WeeklyDigestWorker>(7, TimeUnit.DAYS)
            .setInitialDelay(initialDelayMillis, TimeUnit.MILLISECONDS)
            .build()

        return WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            WeeklyDigestWorker.WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            workRequest,
        )

    }
}
