package com.notepay.core.platform.notification

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.RequiresPermission
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.notepay.MainActivity
import com.notepay.R
import com.notepay.core.platform.widget.WidgetConstants

object NotificationHelper {

    const val CHANNEL_BUDGET_ALERTS = "notepay_budget_alerts"
    const val CHANNEL_WEEKLY_DIGEST = "notepay_weekly_digest"
    const val CHANNEL_DAILY_REMINDERS = "daily_reminders_channel"
    const val CHANNEL_SUBSCRIPTION_REMINDERS = "subscription_reminders"
    internal const val LEGACY_CHANNEL_SUBSCRIPTION_REMINDER = "notepay_subscription_reminder"

    const val NOTIFICATION_ID_BUDGET = 2001
    const val NOTIFICATION_ID_WEEKLY_DIGEST = 2002

    fun createNotificationChannels(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return

        manager.deleteNotificationChannel(LEGACY_CHANNEL_SUBSCRIPTION_REMINDER)

        val budgetChannel = NotificationChannel(
            CHANNEL_BUDGET_ALERTS,
            context.getString(R.string.notif_channel_budget_alerts),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.notif_channel_budget_alerts_desc)
            enableVibration(true)
        }

        val weeklyChannel = NotificationChannel(
            CHANNEL_WEEKLY_DIGEST,
            context.getString(R.string.notif_channel_weekly_digest),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.notif_channel_weekly_digest_desc)
        }

        val dailyChannel = NotificationChannel(
            CHANNEL_DAILY_REMINDERS,
            context.getString(R.string.notif_channel_daily_reminders),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.notif_channel_daily_reminders_desc)
        }

        val subChannel = NotificationChannel(
            CHANNEL_SUBSCRIPTION_REMINDERS,
            context.getString(R.string.notif_subscription_channel_name),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.notif_subscription_channel_desc)
        }

        manager.createNotificationChannels(
            listOf(budgetChannel, weeklyChannel, dailyChannel, subChannel),
        )
    }

    fun hasNotificationPermission(context: Context): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ActivityCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    fun applyFinancialPrivacy(
        context: Context,
        channelId: String,
        builder: NotificationCompat.Builder,
    ): NotificationCompat.Builder {
        val publicNotification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.notif_private_public_title))
            .setContentText(context.getString(R.string.notif_private_public_text))
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
        return builder
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotification)
    }

    /** True means the system accepted the notification attempt, not that the user saw it. */
    fun sendBudgetAlert(
        context: Context,
        isOverspent: Boolean,
        spentFormatted: String,
        limitFormatted: String,
        percentage: Int,
    ): Boolean {
        if (!hasNotificationPermission(context)) return false
        createNotificationChannels(context)
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return false
        val channel = manager.getNotificationChannel(CHANNEL_BUDGET_ALERTS) ?: return false
        if (channel.importance == NotificationManager.IMPORTANCE_NONE) return false

        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(WidgetConstants.EXTRA_NAVIGATE_TO, "stats")
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID_BUDGET,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val title = if (isOverspent) {
            context.getString(R.string.notif_budget_instant_exceeded_title)
        } else {
            context.getString(R.string.notif_budget_instant_warning_title, percentage)
        }

        val content = if (isOverspent) {
            context.getString(R.string.notif_budget_instant_exceeded_content, spentFormatted, limitFormatted)
        } else {
            context.getString(R.string.notif_budget_instant_warning_content, spentFormatted, limitFormatted)
        }

        val notification = applyFinancialPrivacy(
            context = context,
            channelId = CHANNEL_BUDGET_ALERTS,
            builder = NotificationCompat.Builder(context, CHANNEL_BUDGET_ALERTS)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText(content)
                .setStyle(NotificationCompat.BigTextStyle().bigText(content))
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH),
        ).build()

        return try {
            // Permission can be revoked between the initial check and Binder delivery.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ActivityCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) return false
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID_BUDGET, notification)
            true
        } catch (_: SecurityException) {
            false
        }
    }

    @RequiresPermission(Manifest.permission.POST_NOTIFICATIONS)
    fun sendWeeklyDigest(
        context: Context,
        totalSpentFormatted: String,
        comparisonText: String,
        topCategoryText: String,
    ) {
        if (!hasNotificationPermission(context)) return
        createNotificationChannels(context)

        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(WidgetConstants.EXTRA_NAVIGATE_TO, "stats")
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID_WEEKLY_DIGEST,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val title = context.getString(R.string.notif_weekly_digest_title)
        val content = context.getString(
            R.string.notif_weekly_digest_content,
            totalSpentFormatted,
            comparisonText,
            topCategoryText,
        )

        val notification = applyFinancialPrivacy(
            context = context,
            channelId = CHANNEL_WEEKLY_DIGEST,
            builder = NotificationCompat.Builder(context, CHANNEL_WEEKLY_DIGEST)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText(content)
                .setStyle(NotificationCompat.BigTextStyle().bigText(content))
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT),
        ).build()

        NotificationManagerCompat.from(context).notify(NOTIFICATION_ID_WEEKLY_DIGEST, notification)
    }
}
