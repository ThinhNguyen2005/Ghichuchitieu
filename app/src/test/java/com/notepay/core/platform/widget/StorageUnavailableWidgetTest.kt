package com.notepay.core.platform.widget

import android.appwidget.AppWidgetManager
import android.view.View
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import com.google.common.truth.Truth.assertThat
import com.notepay.R
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StorageUnavailableWidgetTest {
    @Test
    fun unavailableViewReplacesFinancialDataWithOpenAppAction() {
        val context = RuntimeEnvironment.getApplication()
        val manager = mockk<AppWidgetManager>()
        val view = slot<RemoteViews>()
        every { manager.updateAppWidget(1, capture(view)) } returns Unit
        StorageUnavailableWidget.publish(context, manager, intArrayOf(1))

        val layout = view.captured.apply(context, FrameLayout(context)) as android.view.ViewGroup
        assertThat((layout.getChildAt(0) as TextView).text.toString()).isEqualTo(context.getString(R.string.storage_unavailable_title))
        assertThat((layout.getChildAt(1) as TextView).text.toString()).isEqualTo(context.getString(R.string.storage_widget_open))
        assertThat(layout.findViewById<View>(R.id.tv_glance_amount)).isNull()
        assertThat(layout.findViewById<View>(R.id.tv_pulse_amount)).isNull()
    }
}
