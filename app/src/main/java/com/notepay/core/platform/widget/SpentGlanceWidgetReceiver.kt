package com.notepay.core.platform.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.os.Bundle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob

class SpentGlanceWidgetReceiver : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        if (appWidgetIds.isEmpty()) return
        val pendingResult = goAsync()
        handleUpdate(
            context = context.applicationContext,
            appWidgetManager = appWidgetManager,
            appWidgetIds = appWidgetIds.copyOf(),
            scope = receiverScope,
            onFinish = { pendingResult?.finish() },
        )
    }

    internal fun handleUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
        scope: CoroutineScope,
        onFinish: () -> Unit,
        timeoutMs: Long = WidgetUpdateCoordinator.DEFAULT_TIMEOUT_MS,
        updateAction: suspend (Context, AppWidgetManager, IntArray) -> Unit = { ctx, manager, ids ->
            WidgetUpdateHelper.updateSpentGlanceWidgetsNow(ctx, manager, ids)
        },
    ): Job {
        val appContext = context.applicationContext
        val idsCopy = appWidgetIds.copyOf()
        return WidgetUpdateCoordinator.launchReceiverUpdate(
            scope = scope,
            onFinish = onFinish,
            timeoutMs = timeoutMs,
        ) {
            updateAction(appContext, appWidgetManager, idsCopy)
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle?,
    ) {
        super.onAppWidgetOptionsChanged(context, appWidgetManager, appWidgetId, newOptions)
        onUpdate(context, appWidgetManager, intArrayOf(appWidgetId))
    }

    private companion object {
        val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
