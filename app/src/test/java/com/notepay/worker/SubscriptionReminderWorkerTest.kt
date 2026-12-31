package com.notepay.worker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import com.google.common.truth.Truth.assertThat
import com.notepay.R
import com.notepay.core.platform.notification.NotificationHelper
import com.notepay.domain.model.Subscription
import com.notepay.domain.money.Money
import com.notepay.domain.repository.SubscriptionRepository
import io.mockk.coEvery
import io.mockk.verify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.TimeZone
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SubscriptionReminderWorkerTest {

    private lateinit var context: Context
    private lateinit var notificationManager: NotificationManager
    private lateinit var subscriptionRepository: SubscriptionRepository

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.cancelAll()
        subscriptionRepository = mockk(relaxed = true)
    }

    @Test
    fun `doWork notifies tomorrow instead of today when due date is 18 hours away on next calendar day`() = runTest {
        val now = Instant.parse("2026-09-15T22:00:00Z")
        val dueTomorrow = Instant.parse("2026-09-16T16:00:00Z")
        val sub = subscription(id = 5L, name = "Netflix", nextDueDate = dueTomorrow, remindDaysBefore = 3)
        every { subscriptionRepository.observeUpcoming(any()) } returns flowOf(listOf(sub))

        val worker = createWorker(now)
        val result = worker.doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.success())
        val expectedId = SubscriptionReminderWorker.NOTIFICATION_BASE_ID + 5
        assertThat(expectedId).isAtLeast(3000)
        val posted = Shadows.shadowOf(notificationManager).getNotification(expectedId)
        assertThat(posted).isNotNull()
        assertThat(posted.channelId).isEqualTo(NotificationHelper.CHANNEL_SUBSCRIPTION_REMINDERS)
        val title = posted.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        assertThat(title).isEqualTo(context.getString(R.string.notif_subscription_due_tomorrow, "Netflix"))
        assertThat(title).isNotEqualTo(context.getString(R.string.notif_subscription_due_today, "Netflix"))
    }

    @Test
    fun `doWork queries 31 day upcoming window and notifies 25 day reminder`() = runTest {
        val now = Instant.parse("2026-09-01T08:00:00Z")
        val dueIn25Days = Instant.parse("2026-09-26T08:00:00Z")
        val sub = subscription(id = 7L, name = "Annual Cloud", nextDueDate = dueIn25Days, remindDaysBefore = 25)
        val limitSlot = slot<Instant>()
        every { subscriptionRepository.observeUpcoming(capture(limitSlot)) } returns flowOf(listOf(sub))

        val worker = createWorker(now)
        val result = worker.doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.success())
        assertThat(limitSlot.captured).isEqualTo(now + 31.days)
        val expectedId = SubscriptionReminderWorker.NOTIFICATION_BASE_ID + 7
        assertThat(expectedId).isAtLeast(3000)
        val posted = Shadows.shadowOf(notificationManager).getNotification(expectedId)
        assertThat(posted).isNotNull()
        assertThat(posted.channelId).isEqualTo(NotificationHelper.CHANNEL_SUBSCRIPTION_REMINDERS)
        val title = posted.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val expectedTitle = context.resources.getQuantityString(
            R.plurals.notif_subscription_due_days,
            25,
            "Annual Cloud",
            25,
        )
        assertThat(title).isEqualTo(expectedTitle)
    }

    @Test
    fun `doWork does not notify overdue subscriptions`() = runTest {
        val now = Instant.parse("2026-09-15T10:00:00Z")
        val overdueSub = subscription(
            id = 9L,
            name = "Expired Gym",
            nextDueDate = Instant.parse("2026-09-13T10:00:00Z"),
            remindDaysBefore = 3,
        )
        every { subscriptionRepository.observeUpcoming(any()) } returns flowOf(listOf(overdueSub))

        val worker = createWorker(now)
        val result = worker.doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.success())
        assertThat(Shadows.shadowOf(notificationManager).allNotifications).isEmpty()
    }

    @Test
    fun `doWork removes legacy duplicate channel and posts with ID above 3000`() = runTest {
        notificationManager.createNotificationChannel(
            NotificationChannel(
                NotificationHelper.LEGACY_CHANNEL_SUBSCRIPTION_REMINDER,
                "Legacy Subscription Channel",
                NotificationManager.IMPORTANCE_HIGH,
            ),
        )
        assertThat(
            notificationManager.getNotificationChannel(NotificationHelper.LEGACY_CHANNEL_SUBSCRIPTION_REMINDER),
        ).isNotNull()

        val now = Instant.parse("2026-09-15T09:00:00Z")
        val dueToday = Instant.parse("2026-09-15T18:00:00Z")
        val sub = subscription(id = 1L, name = "Spotify", nextDueDate = dueToday, remindDaysBefore = 1)
        every { subscriptionRepository.observeUpcoming(any()) } returns flowOf(listOf(sub))

        val worker = createWorker(now)
        val result = worker.doWork()

        assertThat(result).isEqualTo(ListenableWorker.Result.success())
        assertThat(
            notificationManager.getNotificationChannel(NotificationHelper.LEGACY_CHANNEL_SUBSCRIPTION_REMINDER),
        ).isNull()
        assertThat(
            notificationManager.getNotificationChannel(NotificationHelper.CHANNEL_SUBSCRIPTION_REMINDERS),
        ).isNotNull()

        val expectedId = SubscriptionReminderWorker.NOTIFICATION_BASE_ID + 1
        assertThat(expectedId).isAtLeast(3000)
        assertThat(expectedId).isNotEqualTo(NotificationHelper.NOTIFICATION_ID_BUDGET)
        val posted = Shadows.shadowOf(notificationManager).getNotification(expectedId)
        assertThat(posted).isNotNull()
        assertThat(posted.channelId).isEqualTo(NotificationHelper.CHANNEL_SUBSCRIPTION_REMINDERS)
        val title = posted.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        assertThat(title).isEqualTo(context.getString(R.string.notif_subscription_due_today, "Spotify"))
    }

    @Test
    fun blockedStorageReturnsFailureWithoutReadingSubscriptions() = runTest {
        val worker = SubscriptionReminderWorker(
            context,
            mockk<WorkerParameters>(relaxed = true),
            subscriptionRepository,
            mockk<com.notepay.data.local.DatabaseReadiness> { coEvery { ensureReady(any()) } returns false },
        )
        assertThat(worker.doWork()).isEqualTo(ListenableWorker.Result.failure(androidx.work.workDataOf("reason" to "storage_unavailable")))
        verify(exactly = 0) { subscriptionRepository.observeUpcoming(any()) }
        assertThat(Shadows.shadowOf(notificationManager).allNotifications).isEmpty()
    }

    private fun createWorker(now: Instant): SubscriptionReminderWorker {
        val workerParams = mockk<WorkerParameters>(relaxed = true)
        return SubscriptionReminderWorker(
            context,
            workerParams,
            subscriptionRepository,
            mockk<com.notepay.data.local.DatabaseReadiness> { coEvery { ensureReady(any()) } returns true },
        ).apply {
            clock = object : Clock {
                override fun now(): Instant = now
            }
            timeZone = TimeZone.UTC
        }
    }

    private fun subscription(
        id: Long,
        name: String,
        nextDueDate: Instant,
        remindDaysBefore: Int,
    ) = Subscription(
        id = id,
        name = name,
        amount = Money.fromMajorUnit(199_000L),
        category = "subscription",
        nextDueDate = nextDueDate,
        repeatMonths = 1,
        remindDaysBefore = remindDaysBefore,
        note = "",
        isActive = true,
    )
}
