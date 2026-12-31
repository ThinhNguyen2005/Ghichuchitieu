package com.notepay.core.platform.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.notepay.MainActivity
import com.notepay.data.local.LedgerAuthority
import com.notepay.R
import com.notepay.core.designsystem.formatter.MoneyFormatter
import com.notepay.domain.analytics.DailyPulse
import com.notepay.domain.analytics.DailyPulseCalculator
import com.notepay.domain.analytics.DailyPulseDay
import com.notepay.domain.money.Money
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.plus
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock

// shortcut: day rollover relies on updatePeriodMillis (<=30 min stale after midnight);
// upgrade path: schedule an AlarmManager inexact alarm at next local midnight.
object DailyPulseWidgetUpdater {

    private const val REQUEST_CODE_OPEN_APP = 10
    private const val REQUEST_CODE_QUICK_ADD = 11

    private val dotViewIds = intArrayOf(
        R.id.pulse_dot_0,
        R.id.pulse_dot_1,
        R.id.pulse_dot_2,
        R.id.pulse_dot_3,
        R.id.pulse_dot_4,
        R.id.pulse_dot_5,
        R.id.pulse_dot_6,
    )

    private val updaterScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun update(
        context: Context,
        appWidgetManager: AppWidgetManager?,
        ids: IntArray,
    ) {
        if (appWidgetManager == null || ids.isEmpty()) return
        val appContext = context.applicationContext
        val idsCopy = ids.copyOf()
        updaterScope.launch {
            updateNow(appContext, appWidgetManager, idsCopy)
        }
    }

    internal suspend fun updateNow(
        context: Context,
        appWidgetManager: AppWidgetManager?,
        ids: IntArray,
        coordinator: WidgetUpdateCoordinator = WidgetUpdateCoordinator.shared,
        timeoutMs: Long = WidgetUpdateCoordinator.DEFAULT_TIMEOUT_MS,
        entryPointProvider: (Context) -> WidgetEntryPoint = { appContext ->
            EntryPointAccessors.fromApplication(appContext, WidgetEntryPoint::class.java)
        },
        viewFactory: (Context, DailyPulse, Boolean) -> RemoteViews = ::buildViews,
        maskFactory: (Context) -> RemoteViews = ::buildRedactedViews,
    ): WidgetUpdateCoordinator.UpdateResult {
        if (appWidgetManager == null || ids.isEmpty()) {
            return WidgetUpdateCoordinator.UpdateResult.SKIPPED
        }
        val appContext = context.applicationContext
        val entryPoint by lazy { entryPointProvider(appContext) }
        return coordinator.runPrivacyAwareUpdate(
            kind = WidgetUpdateCoordinator.WidgetKind.DAILY_PULSE,
            widgetIds = ids,
            timeoutMs = timeoutMs,
            readHidden = { entryPoint.appSettingsDataStore().homeBalanceHidden.firstOrNull() ?: true },
            maskedData = { FinancialWidgetViews(maskFactory(appContext)) },
            fetch = { hidden ->
                var stamp: LedgerAuthority.Permit? = null
                val views=StorageUnavailableWidget.loadViews(appContext, { entryPoint.databaseReadiness().ensureReady() }) {
                    val lease=entryPoint.localWidgetLedger().currentPermit()
                    if (lease==null) maskFactory(appContext)
                    else {
                        stamp=lease
                        viewFactory(appContext, loadDailyPulseSnapshot(entryPoint,lease), hidden)
                    }
                }
                FinancialWidgetViews(views,stamp)
            },
            commit = { widgetId, stamped ->
                val safe=if (stamped.permit==null || entryPoint.localWidgetLedger().currentPermit()===stamped.permit)
                    stamped.views else maskFactory(appContext)
                appWidgetManager.updateAppWidget(widgetId,safe)
            },
        )
    }

    private suspend fun loadDailyPulseSnapshot(entryPoint: WidgetEntryPoint, permit: LedgerAuthority.Permit): DailyPulse {
        val zone = TimeZone.currentSystemDefault()
        val today = Clock.System.now().toLocalDateTime(zone).date
        val startMs = today.atStartOfDayIn(zone).toEpochMilliseconds()
        val endMs = today.plus(DatePeriod(days = 1)).atStartOfDayIn(zone).toEpochMilliseconds() - 1L

        val snapshot=entryPoint.localWidgetLedger().read(permit,startMs,endMs)
        val occurred=snapshot.dates
        val todayTx=snapshot.transactions
        val walletCurrency=snapshot.wallets.associate { it.id to it.currencyCode }
        val rateRepo = entryPoint.currencyRateRepository()
        val rates = rateRepo.readCachedSnapshot()?.rates ?: rateRepo.offlineFallbackSnapshot().rates

        val pulse = DailyPulseCalculator.calculate(
            occurredAt = occurred,
            todayTransactions = todayTx,
            walletCurrencyById = walletCurrency,
            vndRates = rates,
            today = today,
            zone = zone,
        )
        return pulse
    }

    internal fun buildViews(
        context: Context,
        pulse: DailyPulse,
        hidden: Boolean,
    ): RemoteViews {
        val openAppPendingIntent = createPendingIntent(
            context = context,
            requestCode = REQUEST_CODE_OPEN_APP,
            intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
        )
        val quickAddPendingIntent = createPendingIntent(
            context = context,
            requestCode = REQUEST_CODE_QUICK_ADD,
            intent = Intent(context, MainActivity::class.java).apply {
                action = WidgetConstants.ACTION_QUICK_ADD
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(WidgetConstants.EXTRA_NAVIGATE_TO, "add-transaction")
            },
        )

        val streakText = if (pulse.streakDays > 0) {
            context.resources.getQuantityString(
                R.plurals.widget_pulse_streak_days,
                pulse.streakDays,
                pulse.streakDays,
            )
        } else {
            context.getString(R.string.widget_pulse_streak_start)
        }
        val amountText = MoneyFormatter.format(Money(pulse.todayExpenseVndCents), showAmounts = !hidden)
        val metaText = buildMetaText(context, pulse, hidden)

        return RemoteViews(context.packageName, R.layout.widget_daily_pulse).apply {
            setOnClickPendingIntent(android.R.id.background, openAppPendingIntent)
            setOnClickPendingIntent(R.id.btn_pulse_quick_add, quickAddPendingIntent)
            setTextViewText(R.id.tv_pulse_streak, streakText)
            setTextViewText(
                R.id.tv_pulse_week_ratio,
                context.getString(R.string.widget_pulse_week_ratio, pulse.loggedDaysThisWeek),
            )
            setTextViewText(R.id.tv_pulse_amount, amountText)
            setTextViewText(R.id.tv_pulse_meta, metaText)
            bindDots(this, pulse.week)
            setContentDescription(
                R.id.pulse_week_row,
                context.getString(R.string.widget_pulse_week_cd, pulse.loggedDaysThisWeek),
            )
        }
    }

    internal fun buildRedactedViews(context: Context): RemoteViews =
        buildViews(context, DailyPulse(0, false, 0L, 0, emptyList()), hidden = true).apply {
            setTextViewText(R.id.tv_pulse_streak, "")
            setTextViewText(R.id.tv_pulse_week_ratio, "")
            setTextViewText(R.id.tv_pulse_meta, "")
            dotViewIds.forEach { setImageViewResource(it, R.drawable.widget_pulse_dot_empty) }
            setContentDescription(R.id.pulse_week_row, "")
        }

    private fun buildMetaText(
        context: Context,
        pulse: DailyPulse,
        hidden: Boolean,
    ): String {
        if (pulse.todayTransactionCount > 0) {
            val countText = context.resources.getQuantityString(
                R.plurals.widget_pulse_tx_count,
                pulse.todayTransactionCount,
                pulse.todayTransactionCount,
            )
            if (hidden) return countText
            val detail = when {
                pulse.todayIncomeVndCents > 0L -> context.getString(
                    R.string.widget_pulse_income_tag,
                    MoneyFormatter.formatCompact(Money(pulse.todayIncomeVndCents)),
                )
                !pulse.latestTransactionLabel.isNullOrBlank() -> pulse.latestTransactionLabel
                else -> null
            }
            return if (detail != null) {
                context.getString(R.string.widget_pulse_meta_with_detail, countText, detail)
            } else {
                countText
            }
        }
        return if (pulse.streakDays > 0) {
            context.getString(R.string.widget_pulse_nudge_keep)
        } else {
            context.getString(R.string.widget_pulse_nudge_start)
        }
    }

    private fun bindDots(views: RemoteViews, week: List<DailyPulseDay>) {
        week.forEachIndexed { index, day ->
            if (index >= dotViewIds.size) return@forEachIndexed
            val drawableRes = when {
                day.logged -> R.drawable.widget_pulse_dot_logged
                day.isToday -> R.drawable.widget_pulse_dot_today
                else -> R.drawable.widget_pulse_dot_empty
            }
            views.setImageViewResource(dotViewIds[index], drawableRes)
        }
    }

    private fun createPendingIntent(
        context: Context,
        requestCode: Int,
        intent: Intent,
    ): PendingIntent = PendingIntent.getActivity(
        context,
        requestCode,
        intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}
