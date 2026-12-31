package com.notepay.core.platform.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews
import com.notepay.MainActivity
import com.notepay.R
import com.notepay.domain.money.Money
import com.notepay.core.designsystem.formatter.MoneyFormatter
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock

object WidgetUpdateHelper {

    private val widgetScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun updateQuickActionWidgets(
        context: Context,
        appWidgetManager: AppWidgetManager?,
        appWidgetIds: IntArray,
    ) {
        if (appWidgetManager == null || appWidgetIds.isEmpty()) return

        val launchIntent = Intent(context, MainActivity::class.java).apply {
            action = WidgetConstants.ACTION_QUICK_ADD
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(WidgetConstants.EXTRA_NAVIGATE_TO, "add-transaction")
        }

        val pendingIntent = PendingIntent.getActivity(
            context,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        for (widgetId in appWidgetIds) {
            val views = RemoteViews(context.packageName, R.layout.widget_quick_action).apply {
                setOnClickPendingIntent(android.R.id.background, pendingIntent)
            }
            appWidgetManager.updateAppWidget(widgetId, views)
        }
    }

    fun updateSpentGlanceWidgets(
        context: Context,
        appWidgetManager: AppWidgetManager?,
        appWidgetIds: IntArray,
    ) {
        if (appWidgetManager == null || appWidgetIds.isEmpty()) return

        widgetScope.launch {
            updateSpentGlanceWidgetsNow(context.applicationContext, appWidgetManager, appWidgetIds)
        }
    }

    internal suspend fun updateSpentGlanceWidgetsNow(
        context: Context,
        appWidgetManager: AppWidgetManager?,
        appWidgetIds: IntArray,
    ) {
        if (appWidgetManager == null || appWidgetIds.isEmpty()) return

        try {
            val entryPoint = EntryPointAccessors.fromApplication(
                context.applicationContext,
                WidgetEntryPoint::class.java,
            )

            if (!entryPoint.databaseReadiness().ensureReady()) {
                StorageUnavailableWidget.publish(context, appWidgetManager, appWidgetIds)
                return
            }
            val today = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
            val activeWallet = entryPoint.walletRepository().observeActive().firstOrNull()
                ?: entryPoint.walletRepository().observeAll().firstOrNull()?.firstOrNull()

            val summary = entryPoint.getMonthlySummaryUseCase()(today.year, today.month.number, activeWallet?.id)
                .firstOrNull()
            val totalExpense = summary?.totalExpense ?: Money.ZERO
            val totalIncome = summary?.totalIncome ?: Money.ZERO
            val transactionCount = summary?.transactionCount ?: 0
            val topCategoryName = summary?.byCategory
                ?.maxByOrNull { it.value.amountInCents }
                ?.key
                ?.displayName

            val walletBudget = activeWallet?.budgetLimit
            val globalBudget = entryPoint.budgetSettingsStore().settings.firstOrNull()?.monthlyBudgetCents?.let {
                if (it > 0L) Money(it) else null
            }
            val effectiveBudget = if (walletBudget != null && walletBudget.amountInCents > 0L) {
                walletBudget
            } else {
                globalBudget
            }

            val hidden = entryPoint.appSettingsDataStore().homeBalanceHidden.firstOrNull() ?: false
            val views = buildSpentGlanceViews(
                context = context,
                data = SpentGlanceViewData(
                    month = today.month.number,
                    walletName = activeWallet?.name,
                    totalExpense = totalExpense,
                    totalIncome = totalIncome,
                    transactionCount = transactionCount,
                    topCategoryName = topCategoryName,
                    effectiveBudget = effectiveBudget,
                    hidden = hidden,
                ),
            )
            for (widgetId in appWidgetIds) {
                appWidgetManager.updateAppWidget(widgetId, views)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            StorageUnavailableWidget.publish(context, appWidgetManager, appWidgetIds)
        }
    }

    private data class SpentGlanceViewData(
        val month: Int,
        val walletName: String?,
        val totalExpense: Money,
        val totalIncome: Money,
        val transactionCount: Int,
        val topCategoryName: String?,
        val effectiveBudget: Money?,
        val hidden: Boolean,
    )

    private fun buildSpentGlanceViews(
        context: Context,
        data: SpentGlanceViewData,
    ): RemoteViews {
        val mainIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val mainPendingIntent = PendingIntent.getActivity(
            context,
            1,
            mainIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val quickAddIntent = Intent(context, MainActivity::class.java).apply {
            action = WidgetConstants.ACTION_QUICK_ADD
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(WidgetConstants.EXTRA_NAVIGATE_TO, "add-transaction")
        }
        val quickAddPendingIntent = PendingIntent.getActivity(
            context,
            2,
            quickAddIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val titleText = context.getString(R.string.widget_spent_glance_title, data.month.toString())
        val amountText = MoneyFormatter.format(data.totalExpense, showAmounts = !data.hidden)
        val walletText = data.walletName ?: context.getString(R.string.widget_spent_glance_default_wallet)
        val subText = if (data.hidden) {
            context.getString(R.string.widget_glance_sub_tx_only, data.transactionCount)
        } else {
            context.getString(
                R.string.widget_glance_sub_income_tx,
                MoneyFormatter.formatCompact(data.totalIncome),
                data.transactionCount,
            )
        }

        return RemoteViews(context.packageName, R.layout.widget_spent_glance).apply {
            setOnClickPendingIntent(android.R.id.background, mainPendingIntent)
            setOnClickPendingIntent(R.id.btn_glance_quick_add, quickAddPendingIntent)
            setTextViewText(R.id.tv_glance_title, titleText)
            setTextViewText(R.id.tv_glance_amount, amountText)
            setTextViewText(R.id.tv_glance_wallet, walletText)
            setTextViewText(R.id.tv_glance_sub, subText)
            bindSpentGlanceBudget(this, context, data)
        }
    }

    private fun bindSpentGlanceBudget(
        views: RemoteViews,
        context: Context,
        data: SpentGlanceViewData,
    ) {
        val budget = data.effectiveBudget
        if (budget != null && budget.amountInCents > 0L) {
            val spentCents = data.totalExpense.amountInCents
            val limitCents = budget.amountInCents
            val progressPercent = ((spentCents.toDouble() / limitCents.toDouble()) * 100)
                .toInt()
                .coerceIn(0, 100)

            views.setProgressBar(R.id.glance_progress_bar, 100, progressPercent, false)
            views.setTextViewText(
                R.id.tv_glance_pct,
                context.getString(R.string.widget_glance_pct_format, progressPercent),
            )
            if (data.hidden) {
                val mask = MoneyFormatter.format(data.totalExpense, showAmounts = false)
                views.setTextViewText(
                    R.id.tv_glance_budget,
                    context.getString(R.string.widget_spent_glance_budget_progress, mask, mask, progressPercent),
                )
                views.setViewVisibility(R.id.tv_glance_remaining, View.GONE)
            } else {
                views.setTextViewText(
                    R.id.tv_glance_budget,
                    context.getString(
                        R.string.widget_spent_glance_budget_progress,
                        MoneyFormatter.formatCompact(data.totalExpense),
                        MoneyFormatter.formatCompact(budget),
                        progressPercent,
                    ),
                )
                views.setViewVisibility(R.id.tv_glance_remaining, View.VISIBLE)
                val remainingText = if (spentCents > limitCents) {
                    context.getString(
                        R.string.widget_spent_glance_overspent,
                        MoneyFormatter.formatCompact(Money(spentCents - limitCents)),
                    )
                } else {
                    context.getString(
                        R.string.widget_spent_glance_remaining,
                        MoneyFormatter.formatCompact(Money(limitCents - spentCents)),
                    )
                }
                views.setTextViewText(R.id.tv_glance_remaining, remainingText)
            }
        } else {
            views.setProgressBar(R.id.glance_progress_bar, 100, 0, false)
            views.setTextViewText(R.id.tv_glance_pct, context.getString(R.string.widget_glance_pct_empty))
            views.setTextViewText(R.id.tv_glance_budget, context.getString(R.string.widget_spent_glance_no_budget))
            if (!data.hidden && !data.topCategoryName.isNullOrBlank()) {
                views.setViewVisibility(R.id.tv_glance_remaining, View.VISIBLE)
                views.setTextViewText(
                    R.id.tv_glance_remaining,
                    context.getString(R.string.widget_glance_top_category, data.topCategoryName),
                )
            } else {
                views.setViewVisibility(R.id.tv_glance_remaining, View.GONE)
            }
        }
    }

    fun notifyWidgetsDataChanged(context: Context) {
        val appWidgetManager = AppWidgetManager.getInstance(context) ?: return

        val spentGlanceIds = appWidgetManager.getAppWidgetIds(
            ComponentName(context, SpentGlanceWidgetReceiver::class.java),
        )
        if (spentGlanceIds.isNotEmpty()) {
            updateSpentGlanceWidgets(context, appWidgetManager, spentGlanceIds)
        }

        val quickActionIds = appWidgetManager.getAppWidgetIds(
            ComponentName(context, QuickActionWidgetReceiver::class.java),
        )
        if (quickActionIds.isNotEmpty()) {
            updateQuickActionWidgets(context, appWidgetManager, quickActionIds)
        }

        val dailyPulseIds = appWidgetManager.getAppWidgetIds(
            ComponentName(context, DailyPulseWidgetReceiver::class.java),
        )
        if (dailyPulseIds.isNotEmpty()) {
            DailyPulseWidgetUpdater.update(context, appWidgetManager, dailyPulseIds)
        }
    }
}
