package com.notepay.core.platform.widget

import android.app.Application
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import com.google.common.truth.Truth.assertThat
import com.notepay.R
import com.notepay.core.designsystem.formatter.MoneyFormatter
import com.notepay.domain.analytics.DailyPulse
import com.notepay.domain.money.Money
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Exercise real RemoteViews actions on a reused host view, not mocked view identities. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WidgetRemoteViewsPrivacyTest {

    @Test
    fun `spent glance replaces wallet and clears previously visible amount when reapplied`() {
        val context = RuntimeEnvironment.getApplication()
        val original = WidgetUpdateHelper.SpentGlanceViewData(
            month = 12,
            walletName = "Wallet A",
            totalExpense = Money(23_400_00L),
            totalIncome = Money(45_600_00L),
            transactionCount = 2,
            topCategoryName = "Synthetic category",
            effectiveBudget = Money(100_000_00L),
            hidden = false,
        )
        val view = WidgetUpdateHelper.buildSpentGlanceViews(context, original)
            .apply(context, FrameLayout(context))
        assertThat(view.text(R.id.tv_glance_wallet)).isEqualTo("Wallet A")
        assertThat(view.text(R.id.tv_glance_amount)).isEqualTo(MoneyFormatter.format(original.totalExpense))
        assertThat(view.findViewById<TextView>(R.id.tv_glance_remaining).visibility).isEqualTo(View.VISIBLE)
        assertThat(view.text(R.id.tv_glance_remaining)).isNotEmpty()

        WidgetUpdateHelper.buildSpentGlanceViews(context, original.copy(walletName = "Wallet B", hidden = true))
            .reapply(context, view)

        assertThat(view.text(R.id.tv_glance_wallet)).isEqualTo("Wallet B")
        assertThat(view.text(R.id.tv_glance_amount)).isEqualTo(MoneyFormatter.MASK)
        assertThat(view.text(R.id.tv_glance_sub)).isEqualTo(context.getString(R.string.widget_glance_sub_tx_only, 2))
        assertThat(view.text(R.id.tv_glance_budget)).contains(MoneyFormatter.MASK)
        assertThat(view.findViewById<TextView>(R.id.tv_glance_remaining).visibility).isEqualTo(View.GONE)
        assertThat(view.text(R.id.tv_glance_remaining)).isEmpty()

        WidgetUpdateHelper.buildRedactedSpentGlanceViews(context).reapply(context, view)
        assertThat(view.text(R.id.tv_glance_wallet)).isEmpty()
        assertThat(view.text(R.id.tv_glance_sub)).isEmpty()
        assertThat(view.text(R.id.tv_glance_budget)).isEmpty()
        assertThat(view.text(R.id.tv_glance_pct)).isEmpty()
        assertThat(view.text(R.id.tv_glance_amount)).isEqualTo(MoneyFormatter.MASK)
    }

    @Test
    fun `daily pulse masks amount and removes previous transaction detail on reuse`() {
        val context = RuntimeEnvironment.getApplication()
        val pulse = DailyPulse(
            streakDays = 1,
            loggedToday = true,
            todayExpenseVndCents = 12_300_00L,
            todayTransactionCount = 1,
            week = emptyList(),
            latestTransactionLabel = "Synthetic note",
        )
        val view = DailyPulseWidgetUpdater.buildViews(context, pulse, hidden = false)
            .apply(context, FrameLayout(context))
        assertThat(view.text(R.id.tv_pulse_amount)).isEqualTo(MoneyFormatter.format(Money(pulse.todayExpenseVndCents)))
        assertThat(view.text(R.id.tv_pulse_meta)).contains("Synthetic note")

        DailyPulseWidgetUpdater.buildViews(context, pulse, hidden = true).reapply(context, view)

        assertThat(view.text(R.id.tv_pulse_amount)).isEqualTo(MoneyFormatter.MASK)
        assertThat(view.text(R.id.tv_pulse_meta)).doesNotContain("Synthetic note")
        assertThat(view.text(R.id.tv_pulse_meta)).isEqualTo(
            context.resources.getQuantityString(R.plurals.widget_pulse_tx_count, 1, 1),
        )
        DailyPulseWidgetUpdater.buildRedactedViews(context).reapply(context, view)
        assertThat(view.text(R.id.tv_pulse_amount)).isEqualTo(MoneyFormatter.MASK)
        assertThat(view.text(R.id.tv_pulse_meta)).isEmpty()
        assertThat(view.text(R.id.tv_pulse_streak)).isEmpty()
        assertThat(view.text(R.id.tv_pulse_week_ratio)).isEmpty()
    }

    private fun View.text(id: Int): String = findViewById<TextView>(id).text.toString()
}
