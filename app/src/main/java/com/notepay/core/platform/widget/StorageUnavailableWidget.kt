package com.notepay.core.platform.widget

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.notepay.MainActivity
import com.notepay.R
import kotlinx.coroutines.CancellationException

/** Clears stale financial values instead of rendering an empty or zero balance. */
internal object StorageUnavailableWidget {
    fun createViews(context: Context): RemoteViews {
        val openApp = PendingIntent.getActivity(
            context,
            12,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return RemoteViews(context.packageName, R.layout.widget_storage_unavailable).apply {
            setOnClickPendingIntent(android.R.id.background, openApp)
        }
    }

    /**
     * Called only from the generation-owned fetch, after the privacy mask gate.
     * Construct an unavailable result, never publish directly or after a timeout.
     */
    suspend fun loadViews(
        context: Context,
        readiness: suspend () -> Boolean,
        content: suspend () -> RemoteViews,
    ): RemoteViews {
        val ready = try {
            readiness()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        return if (ready) content() else createViews(context)
    }
}
