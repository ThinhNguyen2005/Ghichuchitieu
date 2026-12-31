package com.notepay.core.platform.widget

import android.content.Context
import android.view.View
import android.widget.RemoteViews
import com.notepay.R
import com.notepay.core.designsystem.formatter.MoneyFormatter
import com.notepay.domain.money.Money

internal fun bindSpentGlanceBudget(
    views: RemoteViews,
    context: Context,
    data: WidgetUpdateHelper.SpentGlanceViewData,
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
