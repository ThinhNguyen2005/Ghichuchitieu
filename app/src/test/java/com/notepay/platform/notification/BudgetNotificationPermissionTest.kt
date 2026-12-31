package com.notepay.platform.notification

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.google.common.truth.Truth.assertThat
import com.notepay.core.platform.notification.NotificationHelper
import com.notepay.core.platform.notification.BudgetAlertNotifier
import com.notepay.data.datastore.AppSettingsDataStore
import com.notepay.data.datastore.BudgetSettings
import com.notepay.data.datastore.BudgetSettingsStore
import com.notepay.domain.TestData
import com.notepay.domain.money.Money
import com.notepay.domain.repository.WalletRepository
import com.notepay.domain.usecase.GetMonthlySummaryUseCase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.TimeZone
import kotlin.time.Clock
import kotlin.time.Instant
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BudgetNotificationPermissionTest {
    @Test
    fun permissionDeniedThenGrantedDoesNotPostUntilAuthorized() {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notifications = Shadows.shadowOf(manager)
        manager.cancelAll()
        notifications.setNotificationsEnabled(true)
        val permissions = Shadows.shadowOf(app)
        permissions.denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertThat(ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS))
            .isEqualTo(PackageManager.PERMISSION_DENIED)
        assertThat(NotificationHelper.sendBudgetAlert(app, false, "85", "100", 85)).isFalse()
        assertThat(notifications.getNotification(NotificationHelper.NOTIFICATION_ID_BUDGET)).isNull()

        permissions.grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertThat(ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS))
            .isEqualTo(PackageManager.PERMISSION_GRANTED)
        assertThat(NotificationHelper.sendBudgetAlert(app, false, "85", "100", 85)).isTrue()
        assertThat(notifications.getNotification(NotificationHelper.NOTIFICATION_ID_BUDGET)).isNotNull()

        manager.cancelAll()
        notifications.setNotificationsEnabled(false)
        assertThat(NotificationHelper.sendBudgetAlert(app, true, "100", "100", 100)).isFalse()
        assertThat(notifications.getNotification(NotificationHelper.NOTIFICATION_ID_BUDGET)).isNull()
    }

    @Test
    fun blockedBudgetChannelDoesNotConsumeThresholdBeforeControlledUserReenable() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notifications = Shadows.shadowOf(manager)
        manager.cancelAll()
        notifications.setNotificationsEnabled(true)
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val channel = NotificationChannel(
            NotificationHelper.CHANNEL_BUDGET_ALERTS, "Budget", NotificationManager.IMPORTANCE_NONE,
        )
        manager.createNotificationChannel(channel)
        assertThat(manager.getNotificationChannel(NotificationHelper.CHANNEL_BUDGET_ALERTS).importance)
            .isEqualTo(NotificationManager.IMPORTANCE_NONE)
        val settings = mockk<AppSettingsDataStore>(relaxed = true)
        val budget = mockk<BudgetSettingsStore>(relaxed = true)
        val wallets = mockk<WalletRepository>(relaxed = true)
        val summary = mockk<GetMonthlySummaryUseCase>()
        val clock = object : Clock { override fun now() = Instant.parse("2026-09-15T10:00:00Z") }
        coEvery { settings.budgetAlertsEnabled } returns flowOf(true)
        coEvery { settings.getBudgetAlertThreshold("wallet_1", "2026-09") } returns 0
        coEvery { budget.settings } returns flowOf(BudgetSettings())
        coEvery { wallets.getById(1L) } returns TestData.wallet(id = 1L, budgetLimit = Money(10000L))
        every { summary.invoke(2026, 9, 1L) } returns flowOf(
            GetMonthlySummaryUseCase.summarize(2026, 9, listOf(TestData.transaction(
                walletId = 1L, amount = Money(8500L), occurredAt = clock.now(),
            ))),
        )
        val notifier = BudgetAlertNotifier(settings, budget, wallets, summary, app, clock = clock, timeZone = TimeZone.UTC)
        notifier.checkAndNotify(1L)
        assertThat(notifications.getNotification(NotificationHelper.NOTIFICATION_ID_BUDGET)).isNull()
        assertThat(manager.getNotificationChannel(NotificationHelper.CHANNEL_BUDGET_ALERTS).importance)
            .isEqualTo(NotificationManager.IMPORTANCE_NONE)
        coVerify(exactly = 0) { settings.recordBudgetAlertNotification(any(), any(), any()) }

        // Test-only system setting simulation: Robolectric 4.18 holds this channel
        // instance, whereas real users re-enable the channel in Android Settings.
        channel.importance = NotificationManager.IMPORTANCE_HIGH
        assertThat(manager.getNotificationChannel(NotificationHelper.CHANNEL_BUDGET_ALERTS).importance)
            .isEqualTo(NotificationManager.IMPORTANCE_HIGH)
        notifier.checkAndNotify(1L)
        assertThat(notifications.getNotification(NotificationHelper.NOTIFICATION_ID_BUDGET)).isNotNull()
        coVerify(exactly = 1) { settings.recordBudgetAlertNotification("wallet_1", "2026-09", 80) }
    }
}
