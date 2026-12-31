package com.notepay.core.platform.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.notepay.MainActivity
import com.notepay.R

/** Clears stale financial values instead of rendering an empty or zero balance. */
internal object StorageUnavailableWidget {
    fun publish(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val openApp = PendingIntent.getActivity(
            context,
            12,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val views = RemoteViews(context.packageName, R.layout.widget_storage_unavailable).apply {
            setOnClickPendingIntent(android.R.id.background, openApp)
        }
        for (id in ids) {
            // Launcher can remove a widget while a refresh is running.
            runCatching { manager.updateAppWidget(id, views) }
        }
    }
}
