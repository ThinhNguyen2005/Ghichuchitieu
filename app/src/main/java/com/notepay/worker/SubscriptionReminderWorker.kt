package com.notepay.worker

import android.app.NotificationManager
import android.content.Context
import androidx.work.workDataOf
import com.notepay.data.local.DatabaseReadiness
import androidx.core.app.NotificationCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.notepay.R
import com.notepay.core.common.AppLogger
import com.notepay.core.common.DiagnosticEvent
import com.notepay.core.designsystem.formatter.MoneyFormatter
import com.notepay.core.platform.notification.NotificationHelper
import com.notepay.domain.repository.SubscriptionRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.datetime.TimeZone
import kotlinx.datetime.daysUntil
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import java.util.concurrent.TimeUnit

/**
 * WorkManager job chạy mỗi ngày một lần.
 * Kiểm tra các subscription sắp đến hạn và gửi push notification.
 */
@HiltWorker
class SubscriptionReminderWorker @AssistedInject constructor(
    @Assisted private val context: Context,
    @Assisted workerParams: WorkerParameters,
    private val subscriptionRepository: SubscriptionRepository,
    private val databaseReadiness: DatabaseReadiness,
) : CoroutineWorker(context, workerParams) {

    internal var clock: Clock = Clock.System
    internal var timeZone: TimeZone = TimeZone.currentSystemDefault()

    override suspend fun doWork(): Result {
        if (!databaseReadiness.ensureReady()) return Result.failure(workDataOf("reason" to "storage_unavailable"))
        NotificationHelper.createNotificationChannels(context)

        val now = clock.now()
        // Cover the full remindDaysBefore range (1..30 days) across timezone boundaries.
        val upcomingLimit = now + UPCOMING_WINDOW_DAYS.days
        val upcoming = subscriptionRepository.observeUpcoming(upcomingLimit).firstOrNull() ?: emptyList()

        val tz = timeZone
        val todayDate = now.toLocalDateTime(tz).date
        upcoming.forEach { subscription ->
            if (!subscription.isActive) return@forEach
            val dueDate = subscription.nextDueDate.toLocalDateTime(tz).date
            val daysUntilDue = todayDate.daysUntil(dueDate)
            if (daysUntilDue in 0..subscription.remindDaysBefore) {
                sendNotification(
                    id = subscription.id.toInt(),
                    name = subscription.name,
                    daysLeft = daysUntilDue,
                    amount = MoneyFormatter.format(subscription.amount),
                    dueDate = dueDate.toString(),
                )
            }
        }

        return Result.success()
    }

    private fun sendNotification(
        id: Int,
        name: String,
        daysLeft: Int,
        amount: String,
        dueDate: String,
    ) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return

        val title = when (daysLeft) {
            0 -> context.getString(R.string.notif_subscription_due_today, name)
            1 -> context.getString(R.string.notif_subscription_due_tomorrow, name)
            else -> context.resources.getQuantityString(
                R.plurals.notif_subscription_due_days,
                daysLeft,
                name,
                daysLeft,
            )
        }
        val body = context.getString(R.string.notif_subscription_renew_format, amount, dueDate)

        val notification = NotificationHelper.applyFinancialPrivacy(
            context = context,
            channelId = NotificationHelper.CHANNEL_SUBSCRIPTION_REMINDERS,
            builder = NotificationCompat.Builder(context, NotificationHelper.CHANNEL_SUBSCRIPTION_REMINDERS)
                .setContentTitle(title)
                .setContentText(body)
                .setSmallIcon(R.drawable.ic_notification)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true),
        ).build()

        manager.notify(NOTIFICATION_BASE_ID + id, notification)
    }

    companion object {
        const val NOTIFICATION_BASE_ID = 3000
        internal const val UPCOMING_WINDOW_DAYS = 31
        const val WORK_NAME = "subscription_reminder_daily"

        /** Lên lịch chạy mỗi ngày một lần. Gọi từ Application.onCreate() */
        fun schedule(context: Context) {
            try {
                val request = PeriodicWorkRequestBuilder<SubscriptionReminderWorker>(
                    1, TimeUnit.DAYS,
                ).build()

                WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                    WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request,
                )
            } catch (_: Exception) {
                // WorkManager might not be initialized (e.g., in Robolectric tests or unsupported environments)
                AppLogger.record(DiagnosticEvent.SUBSCRIPTION_SCHEDULE_FAILED)
            }
        }
    }
}
