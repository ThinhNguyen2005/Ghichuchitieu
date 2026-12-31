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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
        val appContext = context.applicationContext

        val launchIntent = Intent(appContext, MainActivity::class.java).apply {
            action = WidgetConstants.ACTION_QUICK_ADD
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(WidgetConstants.EXTRA_NAVIGATE_TO, "add-transaction")
        }

        val pendingIntent = PendingIntent.getActivity(
            appContext,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        for (widgetId in appWidgetIds) {
            val views = RemoteViews(appContext.packageName, R.layout.widget_quick_action).apply {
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
        val appContext = context.applicationContext
        val idsCopy = appWidgetIds.copyOf()

        widgetScope.launch {
            updateSpentGlanceWidgetsNow(appContext, appWidgetManager, idsCopy)
        }
    }

    internal suspend fun updateSpentGlanceWidgetsNow(
        context: Context,
        appWidgetManager: AppWidgetManager?,
        appWidgetIds: IntArray,
        coordinator: WidgetUpdateCoordinator = WidgetUpdateCoordinator.shared,
        timeoutMs: Long = WidgetUpdateCoordinator.DEFAULT_TIMEOUT_MS,
        entryPointProvider: (Context) -> WidgetEntryPoint = { appContext ->
            EntryPointAccessors.fromApplication(appContext, WidgetEntryPoint::class.java)
        },
        viewFactory: (Context, SpentGlanceViewData) -> RemoteViews = ::buildSpentGlanceViews,
        maskFactory: (Context) -> RemoteViews = ::buildRedactedSpentGlanceViews,
    ): WidgetUpdateCoordinator.UpdateResult {
        if (appWidgetManager == null || appWidgetIds.isEmpty()) {
            return WidgetUpdateCoordinator.UpdateResult.SKIPPED
        }
        val appContext = context.applicationContext
        val entryPoint by lazy { entryPointProvider(appContext) }
        return coordinator.runPrivacyAwareUpdate(
            kind = WidgetUpdateCoordinator.WidgetKind.SPENT_GLANCE,
            widgetIds = appWidgetIds,
            timeoutMs = timeoutMs,
            readHidden = { entryPoint.appSettingsDataStore().homeBalanceHidden.firstOrNull() ?: true },
            maskedData = { maskFactory(appContext) },
            fetch = { hidden ->
                StorageUnavailableWidget.loadViews(appContext, { entryPoint.databaseReadiness().ensureReady() }) {
                    val data = loadSpentGlanceViewData(entryPoint, hidden)
                    viewFactory(appContext, data)
                }
            },
            commit = { widgetId, views ->
                appWidgetManager.updateAppWidget(widgetId, views)
            },
        )
    }

    private suspend fun loadSpentGlanceViewData(entryPoint: WidgetEntryPoint, hidden: Boolean): SpentGlanceViewData {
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

        return SpentGlanceViewData(
            month = today.month.number,
            walletName = activeWallet?.name,
            totalExpense = totalExpense,
            totalIncome = totalIncome,
            transactionCount = transactionCount,
            topCategoryName = topCategoryName,
            effectiveBudget = effectiveBudget,
            hidden = hidden,
        )
    }

    internal data class SpentGlanceViewData(
        val month: Int,
        val walletName: String?,
        val totalExpense: Money,
        val totalIncome: Money,
        val transactionCount: Int,
        val topCategoryName: String?,
        val effectiveBudget: Money?,
        val hidden: Boolean,
    )

    internal fun buildSpentGlanceViews(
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
                views.setTextViewText(R.id.tv_glance_remaining, "")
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
                views.setTextViewText(R.id.tv_glance_remaining, "")
                views.setViewVisibility(R.id.tv_glance_remaining, View.GONE)
            }
        }
    }

    /**
     * The user explicitly enabled hide balance. Replace existing launcher content before any
     * repository queries; failed or slow refresh must not leave the previous amounts visible.
     */
    fun notifyPrivacyChanged(context: Context, hidden: Boolean) {
        val appContext = context.applicationContext
        if (!hidden) {
            notifyWidgetsDataChanged(appContext)
            return
        }
        // Complete the redaction even if the originating ViewModel leaves the screen.
        widgetScope.launch {
            try {
                redactBalances(appContext)
                // Even when the bounded explicit path fails, later refresh retries the retained
                // demand before reading any domain data.
                notifyWidgetsDataChanged(appContext)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Launcher service may be unavailable; later widget refresh can recover.
            }
        }
    }

    private suspend fun redactBalances(context: Context): Unit = withContext(Dispatchers.IO) {
        // Manager/ID lookup can fail before coordinator demand is recorded. Try again a bounded
        // number of times; the persisted privacy preference drives future refreshes on restart.
        repeat(3) { attempt ->
            if (attempt > 0) delay(250L * attempt)
            // An explicit unhide may have happened while this job was backing off.
            val stillHidden = try {
                withTimeoutOrNull(1_000L) {
                    EntryPointAccessors.fromApplication(context, WidgetEntryPoint::class.java)
                        .appSettingsDataStore().homeBalanceHidden.firstOrNull()
                } ?: true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                true
            }
            if (!stillHidden) return@withContext
            val complete = try {
                val manager = AppWidgetManager.getInstance(context) ?: return@repeat
                coroutineScope {
                    listOf(
                        async {
                            redactWidgetKind(context, manager, WidgetUpdateCoordinator.WidgetKind.SPENT_GLANCE,
                                SpentGlanceWidgetReceiver::class.java, ::buildRedactedSpentGlanceViews)
                        },
                        async {
                            redactWidgetKind(context, manager, WidgetUpdateCoordinator.WidgetKind.DAILY_PULSE,
                                DailyPulseWidgetReceiver::class.java, DailyPulseWidgetUpdater::buildRedactedViews)
                        },
                    ).awaitAll().all { it == WidgetUpdateCoordinator.UpdateResult.COMMITTED ||
                        it == WidgetUpdateCoordinator.UpdateResult.SKIPPED }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (complete) return@withContext
        }
    }

    private suspend fun redactWidgetKind(
        context: Context,
        manager: AppWidgetManager,
        kind: WidgetUpdateCoordinator.WidgetKind,
        receiver: Class<*>,
        maskFactory: (Context) -> RemoteViews,
    ): WidgetUpdateCoordinator.UpdateResult = try {
        WidgetUpdateCoordinator.shared.publishPrivacyMask(
            kind = kind,
            widgetIds = manager.getAppWidgetIds(ComponentName(context, receiver)),
            maskedData = { maskFactory(context) },
            commit = { id, views -> manager.updateAppWidget(id, views) },
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        WidgetUpdateCoordinator.UpdateResult.FAILED
    }

    internal fun buildRedactedSpentGlanceViews(context: Context): RemoteViews {
        val month = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).month.number
        return buildSpentGlanceViews(
            context,
            SpentGlanceViewData(month, null, Money.ZERO, Money.ZERO, 0, null, null, true),
        ).apply {
            setTextViewText(R.id.tv_glance_wallet, "")
            setTextViewText(R.id.tv_glance_sub, "")
            setTextViewText(R.id.tv_glance_budget, "")
            setTextViewText(R.id.tv_glance_pct, "")
        }
    }

    /** Refresh the only financial widget scoped to the selected default wallet, off the UI thread. */
    fun notifyDefaultWalletChanged(context: Context) {
        val appContext = context.applicationContext
        widgetScope.launch {
            try {
                val manager = AppWidgetManager.getInstance(appContext) ?: return@launch
                val ids = manager.getAppWidgetIds(ComponentName(appContext, SpentGlanceWidgetReceiver::class.java))
                updateSpentGlanceWidgetsNow(appContext, manager, ids)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The wallet selection has already committed; a launcher failure cannot undo it.
            }
        }
    }

    fun notifyWidgetsDataChanged(context: Context) {
        val appContext = context.applicationContext
        val appWidgetManager = AppWidgetManager.getInstance(appContext) ?: return

        val spentGlanceIds = appWidgetManager.getAppWidgetIds(
            ComponentName(appContext, SpentGlanceWidgetReceiver::class.java),
        )
        if (spentGlanceIds.isNotEmpty()) {
            updateSpentGlanceWidgets(appContext, appWidgetManager, spentGlanceIds)
        }

        val quickActionIds = appWidgetManager.getAppWidgetIds(
            ComponentName(appContext, QuickActionWidgetReceiver::class.java),
        )
        if (quickActionIds.isNotEmpty()) {
            updateQuickActionWidgets(appContext, appWidgetManager, quickActionIds)
        }

        val dailyPulseIds = appWidgetManager.getAppWidgetIds(
            ComponentName(appContext, DailyPulseWidgetReceiver::class.java),
        )
        if (dailyPulseIds.isNotEmpty()) {
            DailyPulseWidgetUpdater.update(appContext, appWidgetManager, dailyPulseIds)
        }
    }
}
