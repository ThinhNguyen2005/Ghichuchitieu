package com.notepay.core.platform.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.widget.RemoteViews
import com.google.common.truth.Truth.assertThat
import com.notepay.core.platform.widget.WidgetUpdateCoordinator.UpdateResult
import com.notepay.core.platform.widget.WidgetUpdateCoordinator.WidgetKind
import com.notepay.data.datastore.AppSettingsDataStore
import com.notepay.data.datastore.BudgetSettings
import com.notepay.data.datastore.BudgetSettingsStore
import com.notepay.data.local.DatabaseReadiness
import com.notepay.data.local.LedgerAuthority
import com.notepay.data.local.LocalWidgetLedger
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import com.notepay.data.mapper.TransactionMapper
import com.notepay.data.mapper.WalletMapper
import androidx.room.Room
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.model.Category
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlin.time.Instant
import java.util.UUID
import kotlin.test.assertFailsWith
import com.notepay.R
import com.notepay.data.remote.CurrencyRateRepository
import com.notepay.data.remote.CurrencyRateSnapshot
import com.notepay.domain.analytics.DailyPulse
import com.notepay.domain.model.Wallet
import com.notepay.domain.money.Money
import com.notepay.domain.usecase.GetMonthlySummaryUseCase
import io.mockk.coEvery
import io.mockk.verify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.math.BigDecimal

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class WidgetUpdateCoordinatorTest {

    @Test
    fun `empty widgetIds returns SKIPPED without fetching or committing`() = runTest {
        val coordinator = WidgetUpdateCoordinator()
        var fetched = false
        var committed = false

        val result = coordinator.runUpdate(
            kind = WidgetKind.SPENT_GLANCE,
            widgetIds = intArrayOf(),
            fetch = {
                fetched = true
                "data"
            },
            commit = { _, _ -> committed = true },
        )

        assertThat(result).isEqualTo(UpdateResult.SKIPPED)
        assertThat(fetched).isFalse()
        assertThat(committed).isFalse()
    }

    @Test
    fun `slow snapshot A finishing after fast snapshot B is dropped and B wins`() = runTest {
        val coordinator = WidgetUpdateCoordinator()
        val startedA = CompletableDeferred<Unit>()
        val releaseA = CompletableDeferred<Unit>()
        val commits = mutableListOf<Pair<Int, String>>()

        val jobA = async {
            coordinator.runUpdate(
                kind = WidgetKind.SPENT_GLANCE,
                widgetIds = intArrayOf(1),
                fetch = {
                    startedA.complete(Unit)
                    releaseA.await()
                    "A"
                },
                commit = { id, value -> commits.add(id to value) },
            )
        }
        startedA.await()

        val resultB = coordinator.runUpdate(
            kind = WidgetKind.SPENT_GLANCE,
            widgetIds = intArrayOf(1),
            fetch = { "B" },
            commit = { id, value -> commits.add(id to value) },
        )
        releaseA.complete(Unit)
        val resultA = jobA.await()

        assertThat(resultB).isEqualTo(UpdateResult.COMMITTED)
        assertThat(resultA).isEqualTo(UpdateResult.STALE_DROPPED)
        assertThat(commits).containsExactly(1 to "B")
    }

    @Test
    fun `partial batch overlap keeps B for shared widget and still commits A for other widget`() = runTest {
        val coordinator = WidgetUpdateCoordinator()
        val startedA = CompletableDeferred<Unit>()
        val releaseA = CompletableDeferred<Unit>()
        val commits = mutableListOf<Pair<Int, String>>()

        val jobA = async {
            coordinator.runUpdate(
                kind = WidgetKind.SPENT_GLANCE,
                widgetIds = intArrayOf(1, 2),
                fetch = {
                    startedA.complete(Unit)
                    releaseA.await()
                    "A"
                },
                commit = { id, value -> commits.add(id to value) },
            )
        }
        startedA.await()

        val resultB = coordinator.runUpdate(
            kind = WidgetKind.SPENT_GLANCE,
            widgetIds = intArrayOf(2),
            fetch = { "B" },
            commit = { id, value -> commits.add(id to value) },
        )
        releaseA.complete(Unit)
        val resultA = jobA.await()

        assertThat(resultB).isEqualTo(UpdateResult.COMMITTED)
        assertThat(resultA).isEqualTo(UpdateResult.COMMITTED)
        assertThat(commits).containsExactly(2 to "B", 1 to "A").inOrder()
    }

    @Test
    fun `different widget kinds with same widgetId do not supersede each other`() = runTest {
        val coordinator = WidgetUpdateCoordinator()
        val startedGlance = CompletableDeferred<Unit>()
        val releaseGlance = CompletableDeferred<Unit>()
        val commits = mutableListOf<String>()

        val glanceJob = async {
            coordinator.runUpdate(
                kind = WidgetKind.SPENT_GLANCE,
                widgetIds = intArrayOf(7),
                fetch = {
                    startedGlance.complete(Unit)
                    releaseGlance.await()
                    "glance"
                },
                commit = { _, value -> commits.add(value) },
            )
        }
        startedGlance.await()

        val pulseResult = coordinator.runUpdate(
            kind = WidgetKind.DAILY_PULSE,
            widgetIds = intArrayOf(7),
            fetch = { "pulse" },
            commit = { _, value -> commits.add(value) },
        )
        releaseGlance.complete(Unit)
        val glanceResult = glanceJob.await()

        assertThat(pulseResult).isEqualTo(UpdateResult.COMMITTED)
        assertThat(glanceResult).isEqualTo(UpdateResult.COMMITTED)
        assertThat(commits).containsExactly("pulse", "glance").inOrder()
    }

    @Test
    fun `timed out update does not commit and prevents older snapshot from overwriting`() = runTest {
        val coordinator = WidgetUpdateCoordinator()
        val startedA = CompletableDeferred<Unit>()
        val releaseA = CompletableDeferred<Unit>()
        val commits = mutableListOf<String>()

        val jobA = async {
            coordinator.runUpdate(
                kind = WidgetKind.SPENT_GLANCE,
                widgetIds = intArrayOf(1),
                fetch = {
                    startedA.complete(Unit)
                    releaseA.await()
                    "stale-A"
                },
                commit = { _, value -> commits.add(value) },
            )
        }
        startedA.await()

        val resultB = coordinator.runUpdate(
            kind = WidgetKind.SPENT_GLANCE,
            widgetIds = intArrayOf(1),
            timeoutMs = 1_000L,
            fetch = {
                delay(5_000L)
                "late-B"
            },
            commit = { _, value -> commits.add(value) },
        )
        releaseA.complete(Unit)
        val resultA = jobA.await()

        assertThat(resultB).isEqualTo(UpdateResult.TIMED_OUT)
        assertThat(resultA).isEqualTo(UpdateResult.STALE_DROPPED)
        assertThat(commits).isEmpty()
    }

    @Test
    fun `failed fetch returns FAILED and subsequent update recovers cleanly`() = runTest {
        val coordinator = WidgetUpdateCoordinator()
        val commits = mutableListOf<String>()

        val failedResult = coordinator.runUpdate(
            kind = WidgetKind.DAILY_PULSE,
            widgetIds = intArrayOf(3),
            fetch = { throw IOException("db unavailable") },
            commit = { _, value -> commits.add(value) },
        )
        val recoveredResult = coordinator.runUpdate(
            kind = WidgetKind.DAILY_PULSE,
            widgetIds = intArrayOf(3),
            fetch = { "recovered" },
            commit = { _, value -> commits.add(value) },
        )

        assertThat(failedResult).isEqualTo(UpdateResult.FAILED)
        assertThat(recoveredResult).isEqualTo(UpdateResult.COMMITTED)
        assertThat(commits).containsExactly("recovered")
    }

    @Test
    fun `CancellationException from fetch propagates and does not commit`() = runTest {
        val coordinator = WidgetUpdateCoordinator()
        var committed = false
        val thrown = runCatching {
            coordinator.runUpdate(
                kind = WidgetKind.SPENT_GLANCE,
                widgetIds = intArrayOf(1),
                fetch = { throw CancellationException("cancelled") },
                commit = { _, _ -> committed = true },
            )
        }.exceptionOrNull()

        assertThat(thrown).isInstanceOf(CancellationException::class.java)
        assertThat(committed).isFalse()
    }

    @Test
    fun `shared timeout deadline covers both fetch and commit`() = runTest {
        val coordinator = WidgetUpdateCoordinator()
        var commitStarted = false
        var commitFinished = false

        val result = coordinator.runUpdate(
            kind = WidgetKind.SPENT_GLANCE,
            widgetIds = intArrayOf(1),
            timeoutMs = 1_000L,
            fetch = {
                delay(700L)
                "A"
            },
            commit = { _, _ ->
                commitStarted = true
                delay(500L)
                commitFinished = true
            },
        )

        assertThat(result).isEqualTo(UpdateResult.TIMED_OUT)
        assertThat(commitStarted).isTrue()
        assertThat(commitFinished).isFalse()
    }

    @Test
    fun `waiting on contended per-key mutex times out without running late commit`() = runTest {
        val coordinator = WidgetUpdateCoordinator()
        val commitEnteredA = CompletableDeferred<Unit>()
        val releaseCommitA = CompletableDeferred<Unit>()
        val commits = mutableListOf<Pair<Int, String>>()

        val jobA = async {
            coordinator.runUpdate(
                kind = WidgetKind.SPENT_GLANCE,
                widgetIds = intArrayOf(1),
                timeoutMs = 10_000L,
                fetch = { "A" },
                commit = { id, value ->
                    commitEnteredA.complete(Unit)
                    releaseCommitA.await()
                    commits.add(id to value)
                },
            )
        }
        commitEnteredA.await()

        val resultB = coordinator.runUpdate(
            kind = WidgetKind.SPENT_GLANCE,
            widgetIds = intArrayOf(1),
            timeoutMs = 1_000L,
            fetch = { "B" },
            commit = { id, value -> commits.add(id to value) },
        )
        releaseCommitA.complete(Unit)
        val resultA = jobA.await()

        assertThat(resultB).isEqualTo(UpdateResult.TIMED_OUT)
        assertThat(resultA).isEqualTo(UpdateResult.COMMITTED)
        assertThat(commits).containsExactly(1 to "A")
    }

    @Test
    fun `cancellation while waiting on contended mutex propagates and never commits`() = runTest {
        val coordinator = WidgetUpdateCoordinator()
        val commitEnteredA = CompletableDeferred<Unit>()
        val releaseCommitA = CompletableDeferred<Unit>()
        val fetchDoneB = CompletableDeferred<Unit>()
        val commits = mutableListOf<Pair<Int, String>>()

        val jobA = async {
            coordinator.runUpdate(
                kind = WidgetKind.DAILY_PULSE,
                widgetIds = intArrayOf(2),
                fetch = { "A" },
                commit = { id, value ->
                    commitEnteredA.complete(Unit)
                    releaseCommitA.await()
                    commits.add(id to value)
                },
            )
        }
        commitEnteredA.await()

        val jobB = async {
            coordinator.runUpdate(
                kind = WidgetKind.DAILY_PULSE,
                widgetIds = intArrayOf(2),
                fetch = {
                    fetchDoneB.complete(Unit)
                    "B"
                },
                commit = { id, value -> commits.add(id to value) },
            )
        }
        fetchDoneB.await()
        runCurrent()
        jobB.cancel()
        releaseCommitA.complete(Unit)

        val resultA = jobA.await()
        assertThat(jobB.isCancelled).isTrue()
        assertThat(resultA).isEqualTo(UpdateResult.COMMITTED)
        assertThat(commits).containsExactly(2 to "A")
    }

    @Test
    fun `launchReceiverUpdate ignores IllegalStateException from already finished PendingResult`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            var calls = 0
            val job = WidgetUpdateCoordinator.launchReceiverUpdate(
                scope = scope,
                onFinish = {
                    calls++
                    throw IllegalStateException("Broadcast already finished")
                },
            ) {
                // completes normally
            }
            advanceUntilIdle()

            assertThat(job.isCompleted).isTrue()
            assertThat(job.isCancelled).isFalse()
            assertThat(calls).isEqualTo(1)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `launchReceiverUpdate calls onFinish exactly once across success error timeout and cancel`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            var successFinishes = 0
            val successJob = WidgetUpdateCoordinator.launchReceiverUpdate(
                scope = scope,
                onFinish = { successFinishes++ },
            ) {
                // completes normally
            }

            var errorFinishes = 0
            val errorJob = WidgetUpdateCoordinator.launchReceiverUpdate(
                scope = scope,
                onFinish = { errorFinishes++ },
            ) {
                throw IOException("boom")
            }

            var timeoutFinishes = 0
            val timeoutJob = WidgetUpdateCoordinator.launchReceiverUpdate(
                scope = scope,
                onFinish = { timeoutFinishes++ },
                timeoutMs = 1_000L,
            ) {
                delay(5_000L)
            }

            var cancelFinishes = 0
            val cancelJob = WidgetUpdateCoordinator.launchReceiverUpdate(
                scope = scope,
                onFinish = { cancelFinishes++ },
            ) {
                throw CancellationException("external cancel")
            }

            advanceUntilIdle()

            assertThat(successJob.isCompleted).isTrue()
            assertThat(successJob.isCancelled).isFalse()
            assertThat(successFinishes).isEqualTo(1)

            assertThat(errorJob.isCompleted).isTrue()
            assertThat(errorJob.isCancelled).isFalse()
            assertThat(errorFinishes).isEqualTo(1)

            assertThat(timeoutJob.isCompleted).isTrue()
            assertThat(timeoutJob.isCancelled).isFalse()
            assertThat(timeoutFinishes).isEqualTo(1)

            assertThat(cancelJob.isCancelled).isTrue()
            assertThat(cancelFinishes).isEqualTo(1)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `launchReceiverUpdate calls onFinish once even when scope is already cancelled`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        scope.cancel()
        var finishes = 0

        val job = WidgetUpdateCoordinator.launchReceiverUpdate(
            scope = scope,
            onFinish = { finishes++ },
        ) {
            // never runs
        }

        assertThat(job.isCancelled).isTrue()
        assertThat(finishes).isEqualTo(1)
    }

    @Test
    fun `spent glance slow wallet A finishing after fast wallet B keeps wallet B`() = runTest {
        val coordinator = WidgetUpdateCoordinator()
        val appContext = mockk<Context>(relaxed = true)
        val activityContext = mockk<Context>(relaxed = true)
        every { activityContext.applicationContext } returns appContext
        every { appContext.applicationContext } returns appContext

        val manager = mockk<AppWidgetManager>(relaxed = true)
        val committed = mutableListOf<Pair<Int, RemoteViews>>()
        every { manager.updateAppWidget(any<Int>(), any<RemoteViews>()) } answers {
            committed.add(firstArg<Int>() to secondArg<RemoteViews>())
        }

        val walletA = createWallet(id = 1L, name = "Wallet A")
        val walletB = createWallet(id = 2L, name = "Wallet B")
        val startedA = CompletableDeferred<Unit>()
        val releaseA = CompletableDeferred<Unit>()
        val entryPointA = createSpentGlanceEntryPoint(
            wallet = walletA,
            summaryFlow = flow {
                startedA.complete(Unit)
                releaseA.await()
                emit(createSummary(month = 12, expenseCents = 100_00L))
            },
            hiddenFlow = flowOf(false),
        )
        val entryPointB = createSpentGlanceEntryPoint(
            wallet = walletB,
            summaryFlow = flowOf(createSummary(month = 12, expenseCents = 250_00L)),
            hiddenFlow = flowOf(false),
        )

        val seenContexts = mutableListOf<Context>()
        val viewsByWallet = mutableMapOf<String, RemoteViews>()
        val factory: (Context, WidgetUpdateHelper.SpentGlanceViewData) -> RemoteViews = { ctx, data ->
            seenContexts.add(ctx)
            viewsByWallet.getOrPut(data.walletName.orEmpty()) { mockk(relaxed = true) }
        }

        val jobA = async {
            WidgetUpdateHelper.updateSpentGlanceWidgetsNow(
                context = activityContext,
                appWidgetManager = manager,
                appWidgetIds = intArrayOf(11),
                coordinator = coordinator,
                entryPointProvider = { entryPointA },
                maskFactory = { mockk(relaxed = true) },
                viewFactory = factory,
            )
        }
        startedA.await()

        val resultB = WidgetUpdateHelper.updateSpentGlanceWidgetsNow(
            context = activityContext,
            appWidgetManager = manager,
            appWidgetIds = intArrayOf(11),
            coordinator = coordinator,
            entryPointProvider = { entryPointB },
            maskFactory = { mockk(relaxed = true) },
            viewFactory = factory,
        )
        releaseA.complete(Unit)
        val resultA = jobA.await()

        assertThat(resultB).isEqualTo(UpdateResult.COMMITTED)
        assertThat(resultA).isEqualTo(UpdateResult.STALE_DROPPED)
        assertThat(committed).containsExactly(11 to viewsByWallet.getValue("Wallet B"))
        assertThat(seenContexts).isNotEmpty()
        seenContexts.forEach { assertThat(it).isSameInstanceAs(appContext) }
    }

    @Test
    fun `spent glance slow unhidden snapshot after fast hideBalance toggle keeps hidden state`() = runTest {
        val coordinator = WidgetUpdateCoordinator()
        val appContext = mockk<Context>(relaxed = true)
        every { appContext.applicationContext } returns appContext
        val manager = mockk<AppWidgetManager>(relaxed = true)
        val committed = mutableListOf<RemoteViews>()
        every { manager.updateAppWidget(any<Int>(), any<RemoteViews>()) } answers {
            committed.add(secondArg())
        }

        val wallet = createWallet(id = 1L, name = "Main")
        val startedUnhidden = CompletableDeferred<Unit>()
        val releaseUnhidden = CompletableDeferred<Unit>()
        val entryPointUnhidden = createSpentGlanceEntryPoint(
            wallet = wallet,
            summaryFlow = flowOf(createSummary(month = 12, expenseCents = 999_00L)),
            hiddenFlow = flow {
                startedUnhidden.complete(Unit)
                releaseUnhidden.await()
                emit(false)
            },
        )
        val entryPointHidden = createSpentGlanceEntryPoint(
            wallet = wallet,
            summaryFlow = flowOf(createSummary(month = 12, expenseCents = 999_00L)),
            hiddenFlow = flowOf(true),
        )

        val viewsByHidden = mutableMapOf<Boolean, RemoteViews>()
        val factory: (Context, WidgetUpdateHelper.SpentGlanceViewData) -> RemoteViews = { _, data ->
            viewsByHidden.getOrPut(data.hidden) { mockk(relaxed = true) }
        }

        val slowJob = async {
            WidgetUpdateHelper.updateSpentGlanceWidgetsNow(
                context = appContext,
                appWidgetManager = manager,
                appWidgetIds = intArrayOf(12),
                coordinator = coordinator,
                entryPointProvider = { entryPointUnhidden },
                maskFactory = { mockk(relaxed = true) },
                viewFactory = factory,
            )
        }
        startedUnhidden.await()

        val hiddenResult = WidgetUpdateHelper.updateSpentGlanceWidgetsNow(
            context = appContext,
            appWidgetManager = manager,
            appWidgetIds = intArrayOf(12),
            coordinator = coordinator,
            entryPointProvider = { entryPointHidden },
            maskFactory = { mockk(relaxed = true) },
            viewFactory = factory,
        )
        releaseUnhidden.complete(Unit)
        val slowResult = slowJob.await()

        assertThat(hiddenResult).isEqualTo(UpdateResult.COMMITTED)
        assertThat(slowResult).isEqualTo(UpdateResult.STALE_DROPPED)
        assertThat(committed).hasSize(2)
        assertThat(committed.last()).isSameInstanceAs(viewsByHidden.getValue(true))
    }

    @Test
    fun `spent glance timeout error and recovery behave cleanly`() = runTest {
        val coordinator = WidgetUpdateCoordinator()
        val appContext = mockk<Context>(relaxed = true)
        every { appContext.applicationContext } returns appContext
        val manager = mockk<AppWidgetManager>(relaxed = true)
        val committed = mutableListOf<RemoteViews>()
        every { manager.updateAppWidget(any<Int>(), any<RemoteViews>()) } answers {
            committed.add(secondArg())
        }

        val wallet = createWallet(id = 1L, name = "Main")
        val timeoutEntryPoint = createSpentGlanceEntryPoint(
            wallet = wallet,
            summaryFlow = flow {
                delay(5_000L)
                emit(createSummary(month = 12, expenseCents = 100_00L))
            },
            hiddenFlow = flowOf(false),
        )
        val failingEntryPoint = createSpentGlanceEntryPoint(
            wallet = wallet,
            summaryFlow = flow { throw IOException("query failed") },
            hiddenFlow = flowOf(false),
        )
        val okEntryPoint = createSpentGlanceEntryPoint(
            wallet = wallet,
            summaryFlow = flowOf(createSummary(month = 12, expenseCents = 50_00L)),
            hiddenFlow = flowOf(true),
        )
        val recoveredView = mockk<RemoteViews>(relaxed = true)

        val timeoutResult = WidgetUpdateHelper.updateSpentGlanceWidgetsNow(
            context = appContext,
            appWidgetManager = manager,
            appWidgetIds = intArrayOf(15),
            coordinator = coordinator,
            timeoutMs = 1_000L,
            entryPointProvider = { timeoutEntryPoint },
            maskFactory = { mockk(relaxed = true) },
            viewFactory = { _, _ -> mockk(relaxed = true) },
        )
        val errorResult = WidgetUpdateHelper.updateSpentGlanceWidgetsNow(
            context = appContext,
            appWidgetManager = manager,
            appWidgetIds = intArrayOf(15),
            coordinator = coordinator,
            entryPointProvider = { failingEntryPoint },
            maskFactory = { mockk(relaxed = true) },
            viewFactory = { _, _ -> mockk(relaxed = true) },
        )
        val recoveryResult = WidgetUpdateHelper.updateSpentGlanceWidgetsNow(
            context = appContext,
            appWidgetManager = manager,
            appWidgetIds = intArrayOf(15),
            coordinator = coordinator,
            entryPointProvider = { okEntryPoint },
            maskFactory = { mockk(relaxed = true) },
            viewFactory = { _, _ -> recoveredView },
        )

        assertThat(timeoutResult).isEqualTo(UpdateResult.TIMED_OUT)
        assertThat(errorResult).isEqualTo(UpdateResult.FAILED)
        assertThat(recoveryResult).isEqualTo(UpdateResult.COMMITTED)
        assertThat(committed).hasSize(2)
        assertThat(committed.last()).isSameInstanceAs(recoveredView)
    }

    @Test
    fun `daily pulse slow unhidden snapshot after fast hideBalance toggle keeps hidden state`() = runTest {
        val coordinator = WidgetUpdateCoordinator()
        val appContext = mockk<Context>(relaxed = true)
        val activityContext = mockk<Context>(relaxed = true)
        every { activityContext.applicationContext } returns appContext
        every { appContext.applicationContext } returns appContext

        val manager = mockk<AppWidgetManager>(relaxed = true)
        val committed = mutableListOf<RemoteViews>()
        every { manager.updateAppWidget(any<Int>(), any<RemoteViews>()) } answers {
            committed.add(secondArg())
        }

        val startedUnhidden = CompletableDeferred<Unit>()
        val releaseUnhidden = CompletableDeferred<Unit>()
        val entryPointUnhidden = createDailyPulseEntryPoint(
            hiddenFlow = flow {
                startedUnhidden.complete(Unit)
                releaseUnhidden.await()
                emit(false)
            },
        )
        val entryPointHidden = createDailyPulseEntryPoint(hiddenFlow = flowOf(true))

        val seenContexts = mutableListOf<Context>()
        val viewsByHidden = mutableMapOf<Boolean, RemoteViews>()
        val factory: (Context, DailyPulse, Boolean) -> RemoteViews = { ctx, _, hidden ->
            seenContexts.add(ctx)
            viewsByHidden.getOrPut(hidden) { mockk(relaxed = true) }
        }

        val slowJob = async {
            DailyPulseWidgetUpdater.updateNow(
                context = activityContext,
                appWidgetManager = manager,
                ids = intArrayOf(21),
                coordinator = coordinator,
                entryPointProvider = { entryPointUnhidden },
                maskFactory = { mockk(relaxed = true) },
                viewFactory = factory,
            )
        }
        startedUnhidden.await()

        val hiddenResult = DailyPulseWidgetUpdater.updateNow(
            context = activityContext,
            appWidgetManager = manager,
            ids = intArrayOf(21),
            coordinator = coordinator,
            entryPointProvider = { entryPointHidden },
            maskFactory = { mockk(relaxed = true) },
            viewFactory = factory,
        )
        releaseUnhidden.complete(Unit)
        val slowResult = slowJob.await()

        assertThat(hiddenResult).isEqualTo(UpdateResult.COMMITTED)
        assertThat(slowResult).isEqualTo(UpdateResult.STALE_DROPPED)
        assertThat(committed).hasSize(2)
        assertThat(committed.last()).isSameInstanceAs(viewsByHidden.getValue(true))
        assertThat(seenContexts).isNotEmpty()
        seenContexts.forEach { assertThat(it).isSameInstanceAs(appContext) }
    }

    @Test
    fun `daily pulse timeout error recovery and cancellation propagate cleanly`() = runTest {
        val coordinator = WidgetUpdateCoordinator()
        val appContext = mockk<Context>(relaxed = true)
        every { appContext.applicationContext } returns appContext
        val manager = mockk<AppWidgetManager>(relaxed = true)
        val committed = mutableListOf<RemoteViews>()
        every { manager.updateAppWidget(any<Int>(), any<RemoteViews>()) } answers {
            committed.add(secondArg())
        }

        val timeoutEntryPoint = createDailyPulseEntryPoint(
            hiddenFlow = flow {
                delay(5_000L)
                emit(false)
            },
        )
        val failingEntryPoint = createDailyPulseEntryPoint(
            hiddenFlow = flow { throw IOException("storage error") },
        )
        val cancelEntryPoint = createDailyPulseEntryPoint(
            hiddenFlow = flow { throw CancellationException("cancelled") },
        )
        val okEntryPoint = createDailyPulseEntryPoint(hiddenFlow = flowOf(true))
        val recoveredView = mockk<RemoteViews>(relaxed = true)

        val timeoutResult = DailyPulseWidgetUpdater.updateNow(
            context = appContext,
            appWidgetManager = manager,
            ids = intArrayOf(22),
            coordinator = coordinator,
            timeoutMs = 1_000L,
            entryPointProvider = { timeoutEntryPoint },
            maskFactory = { mockk(relaxed = true) },
            viewFactory = { _, _, _ -> mockk(relaxed = true) },
        )
        val errorResult = DailyPulseWidgetUpdater.updateNow(
            context = appContext,
            appWidgetManager = manager,
            ids = intArrayOf(22),
            coordinator = coordinator,
            entryPointProvider = { failingEntryPoint },
            maskFactory = { mockk(relaxed = true) },
            viewFactory = { _, _, _ -> mockk(relaxed = true) },
        )
        val cancelledThrown = runCatching {
            DailyPulseWidgetUpdater.updateNow(
                context = appContext,
                appWidgetManager = manager,
                ids = intArrayOf(22),
                coordinator = coordinator,
                entryPointProvider = { cancelEntryPoint },
                maskFactory = { mockk(relaxed = true) },
                viewFactory = { _, _, _ -> mockk(relaxed = true) },
            )
        }.exceptionOrNull()
        val recoveryResult = DailyPulseWidgetUpdater.updateNow(
            context = appContext,
            appWidgetManager = manager,
            ids = intArrayOf(22),
            coordinator = coordinator,
            entryPointProvider = { okEntryPoint },
            maskFactory = { mockk(relaxed = true) },
            viewFactory = { _, _, _ -> recoveredView },
        )

        assertThat(timeoutResult).isEqualTo(UpdateResult.TIMED_OUT)
        assertThat(errorResult).isEqualTo(UpdateResult.FAILED)
        assertThat(cancelledThrown).isInstanceOf(CancellationException::class.java)
        assertThat(recoveryResult).isEqualTo(UpdateResult.COMMITTED)
        assertThat(committed).hasSize(4)
        assertThat(committed.last()).isSameInstanceAs(recoveredView)
    }

    @Test
    fun `receivers use applicationContext copy ids and finish exactly once`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val appContext = mockk<Context>(relaxed = true)
            val activityContext = mockk<Context>(relaxed = true)
            every { activityContext.applicationContext } returns appContext
            every { appContext.applicationContext } returns appContext
            val manager = mockk<AppWidgetManager>(relaxed = true)

            val mutableIds = intArrayOf(31, 32)
            var pulseSeenContext: Context? = null
            var pulseSeenIds: IntArray? = null
            var pulseFinishes = 0
            DailyPulseWidgetReceiver().handleUpdate(
                context = activityContext,
                appWidgetManager = manager,
                appWidgetIds = mutableIds,
                scope = scope,
                onFinish = { pulseFinishes++ },
                updateAction = { ctx, _, ids ->
                    pulseSeenContext = ctx
                    pulseSeenIds = ids
                },
            )
            mutableIds[0] = 999

            var glanceSeenContext: Context? = null
            var glanceFinishes = 0
            SpentGlanceWidgetReceiver().handleUpdate(
                context = activityContext,
                appWidgetManager = manager,
                appWidgetIds = intArrayOf(41),
                scope = scope,
                onFinish = { glanceFinishes++ },
                updateAction = { ctx, _, _ ->
                    glanceSeenContext = ctx
                    throw IOException("transient failure")
                },
            )

            advanceUntilIdle()

            assertThat(pulseSeenContext).isSameInstanceAs(appContext)
            assertThat(pulseSeenIds?.toList()).containsExactly(31, 32).inOrder()
            assertThat(pulseFinishes).isEqualTo(1)
            assertThat(glanceSeenContext).isSameInstanceAs(appContext)
            assertThat(glanceFinishes).isEqualTo(1)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `absent privacy state never defaults to visible balances`() = runTest {
        val context = mockk<Context>(relaxed = true)
        every { context.applicationContext } returns context
        val manager = mockk<AppWidgetManager>(relaxed = true)
        val flags = mutableListOf<Boolean>()
        val wallet = createWallet(1L, "Main")

        val glance = WidgetUpdateHelper.updateSpentGlanceWidgetsNow(
            context = context,
            appWidgetManager = manager,
            appWidgetIds = intArrayOf(52),
            coordinator = WidgetUpdateCoordinator(),
            entryPointProvider = {
                createSpentGlanceEntryPoint(wallet, flowOf(createSummary(12, 100_00L)), flowOf())
            },
            maskFactory = { mockk(relaxed = true) },
            viewFactory = { _, data ->
                flags.add(data.hidden)
                mockk(relaxed = true)
            },
        )
        val pulse = DailyPulseWidgetUpdater.updateNow(
            context = context,
            appWidgetManager = manager,
            ids = intArrayOf(53),
            coordinator = WidgetUpdateCoordinator(),
            entryPointProvider = { createDailyPulseEntryPoint(flowOf()) },
            maskFactory = { mockk(relaxed = true) },
            viewFactory = { _, _, hidden ->
                flags.add(hidden)
                mockk(relaxed = true)
            },
        )

        assertThat(glance).isEqualTo(UpdateResult.COMMITTED)
        assertThat(pulse).isEqualTo(UpdateResult.COMMITTED)
        assertThat(flags).containsExactly(true, true)
    }

    @Test
    fun `explicit mask supersedes visible refresh despite subsequent repository failure`() = runTest {
        val coordinator = WidgetUpdateCoordinator()
        val commits = mutableListOf<String>()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val ids = intArrayOf(63)
        coordinator.runUpdate(WidgetKind.SPENT_GLANCE, ids, fetch = { "visible" }, commit = { _, v -> commits.add(v) })
        val stale = async {
            coordinator.runUpdate(
                kind = WidgetKind.SPENT_GLANCE,
                widgetIds = ids,
                fetch = {
                    started.complete(Unit)
                    release.await()
                    "old visible"
                },
                commit = { _, v -> commits.add(v) },
            )
        }
        started.await()
        val hidden = coordinator.publishPrivacyMask(WidgetKind.SPENT_GLANCE, ids, { "masked" }) { _, v -> commits.add(v) }
        val failed = coordinator.runUpdate<String>(
            kind = WidgetKind.SPENT_GLANCE,
            widgetIds = ids,
            fetch = { throw IOException("query failed") },
            commit = { _, v -> commits.add(v) },
        )
        release.complete(Unit)
        assertThat(hidden).isEqualTo(UpdateResult.COMMITTED)
        assertThat(failed).isEqualTo(UpdateResult.FAILED)
        assertThat(stale.await()).isEqualTo(UpdateResult.STALE_DROPPED)
        assertThat(commits).containsExactly("visible", "masked").inOrder()
    }

    @Test
    fun `new failed refresh cannot supersede mask waiting for existing commit`() = runTest {
        val coordinator = WidgetUpdateCoordinator()
        val commits = mutableListOf<String>()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val ids = intArrayOf(64)
        val old = async {
            coordinator.runUpdate(
                kind = WidgetKind.DAILY_PULSE,
                widgetIds = ids,
                fetch = { "visible" },
                commit = { _, value ->
                    entered.complete(Unit)
                    release.await()
                    commits.add(value)
                },
            )
        }
        entered.await()
        val mask = async {
            coordinator.publishPrivacyMask(WidgetKind.DAILY_PULSE, ids, { "masked" }) { _, v -> commits.add(v) }
        }
        runCurrent()
        val failed = coordinator.runUpdate<String>(
            kind = WidgetKind.DAILY_PULSE,
            widgetIds = ids,
            fetch = { throw IOException("offline") },
            commit = { _, v -> commits.add(v) },
        )
        release.complete(Unit)
        assertThat(old.await()).isEqualTo(UpdateResult.COMMITTED)
        assertThat(mask.await()).isEqualTo(UpdateResult.COMMITTED)
        assertThat(failed).isEqualTo(UpdateResult.FAILED)
        assertThat(commits).containsExactly("visible", "masked").inOrder()
    }

    @Test
    fun `mask timeout then commit error retries before domain query`() = runTest {
        val coordinator = WidgetUpdateCoordinator()
        val commits = mutableListOf("previous visible")
        var attempts = 0
        val result = coordinator.runPrivacyAwareUpdate(
            kind = WidgetKind.SPENT_GLANCE,
            widgetIds = intArrayOf(80),
            readHidden = { true },
            maskedData = { "mask" },
            fetch = {
                assertThat(commits.last()).isEqualTo("mask")
                delay(9_000L)
                "new hidden content"
            },
            commit = { _, value ->
                attempts++
                when (attempts) {
                    1 -> delay(3_000L)
                    2 -> throw IOException("temporary manager error")
                    else -> commits.add(value)
                }
            },
        )
        assertThat(attempts).isEqualTo(3)
        assertThat(result).isEqualTo(UpdateResult.TIMED_OUT)
        assertThat(testScheduler.currentTime).isEqualTo(WidgetUpdateCoordinator.DEFAULT_TIMEOUT_MS)
        assertThat(commits).containsExactly("previous visible", "mask").inOrder()
    }

    @Test
    fun `privacy read mask and fetch share one cooperative deadline`() = runTest {
        val coordinator = WidgetUpdateCoordinator()
        val commits = mutableListOf<String>()
        val startedAt = testScheduler.currentTime
        val result = coordinator.runPrivacyAwareUpdate(
            kind = WidgetKind.SPENT_GLANCE,
            widgetIds = intArrayOf(83),
            timeoutMs = 1_000L,
            readHidden = {
                delay(200L)
                true
            },
            maskedData = { "mask" },
            fetch = {
                delay(600L)
                "hidden content"
            },
            commit = { _, data ->
                if (data == "mask") delay(400L)
                commits.add(data)
            },
        )
        assertThat(result).isEqualTo(UpdateResult.TIMED_OUT)
        assertThat(commits).containsExactly("mask")
        assertThat(testScheduler.currentTime - startedAt).isEqualTo(1_000L)
    }

    @Test
    fun `privacy lookup reserves redaction time and deadline preserves unfulfilled mask demand`() = runTest {
        val coordinator = WidgetUpdateCoordinator()
        val ids = intArrayOf(84)
        val commits = mutableListOf("previous visible")
        val startedAt = testScheduler.currentTime
        val timedOut = coordinator.runPrivacyAwareUpdate(
            kind = WidgetKind.DAILY_PULSE,
            widgetIds = ids,
            timeoutMs = 1_000L,
            readHidden = {
                delay(3_000L)
                false
            },
            maskedData = { "mask" },
            fetch = { error("must not query with unknown privacy preference") },
            commit = { _, value ->
                delay(900L)
                commits.add(value)
            },
        )
        assertThat(timedOut).isEqualTo(UpdateResult.TIMED_OUT)
        assertThat(testScheduler.currentTime - startedAt).isEqualTo(1_000L)
        assertThat(commits).containsExactly("previous visible")

        val blocked = coordinator.runUpdate(
            kind = WidgetKind.DAILY_PULSE,
            widgetIds = ids,
            fetch = { "visible" },
            commit = { _, value -> commits.add(value) },
        )
        assertThat(blocked).isEqualTo(UpdateResult.STALE_DROPPED)
        val recovered = coordinator.runPrivacyAwareUpdate(
            kind = WidgetKind.DAILY_PULSE,
            widgetIds = ids,
            readHidden = { true },
            maskedData = { "mask" },
            fetch = {
                assertThat(commits.last()).isEqualTo("mask")
                throw IOException("database unavailable")
            },
            commit = { _, value -> commits.add(value) },
        )
        assertThat(recovered).isEqualTo(UpdateResult.FAILED)
        assertThat(commits).containsExactly("previous visible", "mask").inOrder()
    }

    @Test
    fun `exhausted mask retries preserve demand and next hidden refresh recovers before fetch`() = runTest {
        val coordinator = WidgetUpdateCoordinator()
        val commits = mutableListOf("previous visible")
        var attempts = 0
        var fetched = false
        val failed = coordinator.runPrivacyAwareUpdate(
            kind = WidgetKind.DAILY_PULSE,
            widgetIds = intArrayOf(81),
            readHidden = { true },
            maskedData = { "mask" },
            fetch = {
                fetched = true
                "unexpected"
            },
            commit = { _, _ ->
                attempts++
                throw IOException("manager unavailable")
            },
        )
        assertThat(failed).isEqualTo(UpdateResult.FAILED)
        assertThat(attempts).isEqualTo(3)
        assertThat(fetched).isFalse()
        assertThat(commits).containsExactly("previous visible")
        // A generic old caller cannot publish while unresolved redaction demand is retained.
        assertThat(
            coordinator.runUpdate(
                kind = WidgetKind.DAILY_PULSE,
                widgetIds = intArrayOf(81),
                fetch = { "unmasked" },
                commit = { _, v -> commits.add(v) },
            ),
        ).isEqualTo(UpdateResult.STALE_DROPPED)
        val recovered = coordinator.runPrivacyAwareUpdate(
            kind = WidgetKind.DAILY_PULSE,
            widgetIds = intArrayOf(81),
            readHidden = { true },
            maskedData = { "mask" },
            fetch = {
                assertThat(commits.last()).isEqualTo("mask")
                throw IOException("data offline")
            },
            commit = { _, v -> commits.add(v) },
        )
        assertThat(recovered).isEqualTo(UpdateResult.FAILED)
        assertThat(commits).containsExactly("previous visible", "mask").inOrder()
    }

    @Test
    fun `new confirmed unhide prevents stale failed mask retry from replacing visible data`() = runTest {
        val coordinator = WidgetUpdateCoordinator()
        val ids = intArrayOf(85)
        val commits = mutableListOf("old visible")
        val firstMaskAttempt = CompletableDeferred<Unit>()
        var attempts = 0
        val oldHide = async {
            coordinator.publishPrivacyMask(WidgetKind.SPENT_GLANCE, ids, { "mask" }) { _, data ->
                attempts++
                if (attempts == 1) {
                    firstMaskAttempt.complete(Unit)
                    throw IOException("temporary launcher failure")
                }
                commits.add(data)
            }
        }
        firstMaskAttempt.await()
        val unhidden = coordinator.runPrivacyAwareUpdate(
            kind = WidgetKind.SPENT_GLANCE,
            widgetIds = ids,
            readHidden = { false },
            maskedData = { "mask" },
            fetch = { "new visible" },
            commit = { _, data -> commits.add(data) },
        )
        assertThat(unhidden).isEqualTo(UpdateResult.COMMITTED)
        oldHide.await()
        assertThat(commits).containsExactly("old visible", "new visible").inOrder()
        assertThat(attempts).isEqualTo(1)
    }

    @Test
    fun `fresh coordinator masks prior launcher view from persisted hidden preference`() = runTest {
        val coordinator = WidgetUpdateCoordinator()
        val commits = mutableListOf("previous process visible")
        val result = coordinator.runPrivacyAwareUpdate(
            kind = WidgetKind.SPENT_GLANCE,
            widgetIds = intArrayOf(82),
            readHidden = { true },
            maskedData = { "mask" },
            fetch = {
                assertThat(commits.last()).isEqualTo("mask")
                throw IOException("database not ready")
            },
            commit = { _, v -> commits.add(v) },
        )
        assertThat(result).isEqualTo(UpdateResult.FAILED)
        assertThat(commits).containsExactly("previous process visible", "mask").inOrder()
    }

    private fun createWallet(id: Long, name: String): Wallet = Wallet(
        id = id,
        name = name,
        initialBalance = Money.ZERO,
        iconKey = Wallet.ICON_CASH,
        colorKey = Wallet.COLOR_PRIMARY,
        isActive = true,
    )

    private fun createSummary(
        month: Int,
        expenseCents: Long,
    ): GetMonthlySummaryUseCase.Summary = GetMonthlySummaryUseCase.Summary(
        year = 2026,
        month = month,
        totalIncome = Money.ZERO,
        totalExpense = Money(expenseCents),
        balance = Money(-expenseCents),
        byCategory = emptyMap(),
        byIncomeCategory = emptyMap(),
        transactions = emptyList(),
    )

    @Test
    fun `slow unavailable spent glance cannot overwrite a recovered generation`() = runTest {
        val coordinator = WidgetUpdateCoordinator()
        val context = RuntimeEnvironment.getApplication()
        val manager = mockk<AppWidgetManager>(relaxed = true)
        val commits = mutableListOf<RemoteViews>()
        every { manager.updateAppWidget(any<Int>(), any<RemoteViews>()) } answers {
            commits.add(secondArg())
        }
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val blocked = mockk<DatabaseReadiness> {
            coEvery { ensureReady() } coAnswers {
                entered.complete(Unit)
                release.await()
                false
            }
        }
        val oldEntry = createSpentGlanceEntryPoint(
            createWallet(1L, "Synthetic A"), flowOf(createSummary(12, 100L)), flowOf(false),
        )
        every { oldEntry.databaseReadiness() } returns blocked
        val newEntry = createSpentGlanceEntryPoint(
            createWallet(2L, "Synthetic B"), flowOf(createSummary(12, 200L)), flowOf(false),
        )
        val recoveredViews = mockk<RemoteViews>()
        val old = async {
            WidgetUpdateHelper.updateSpentGlanceWidgetsNow(
                context, manager, intArrayOf(91), coordinator = coordinator,
                entryPointProvider = { oldEntry },
                viewFactory = { _, _ -> error("Blocked database must not read financial state") },
            )
        }
        entered.await()
        val recovered = WidgetUpdateHelper.updateSpentGlanceWidgetsNow(
            context, manager, intArrayOf(91), coordinator = coordinator,
            entryPointProvider = { newEntry }, viewFactory = { _, _ -> recoveredViews },
        )
        release.complete(Unit)
        assertThat(recovered).isEqualTo(UpdateResult.COMMITTED)
        assertThat(old.await()).isEqualTo(UpdateResult.STALE_DROPPED)
        assertThat(commits).containsExactly(recoveredViews)
        verify(exactly = 0) { oldEntry.localWidgetLedger() }
    }

    @Test
    fun `daily pulse masks before probing blocked storage and unavailable is gated`() = runTest {
        val coordinator = WidgetUpdateCoordinator()
        val context = RuntimeEnvironment.getApplication()
        val manager = mockk<AppWidgetManager>(relaxed = true)
        val commits = mutableListOf<RemoteViews>()
        every { manager.updateAppWidget(any<Int>(), any<RemoteViews>()) } answers {
            commits.add(secondArg())
        }
        val mask = mockk<RemoteViews>()
        val blocked = mockk<DatabaseReadiness> {
            coEvery { ensureReady() } coAnswers {
                assertThat(commits).containsExactly(mask)
                false
            }
        }
        val entry = createDailyPulseEntryPoint(flowOf(true))
        every { entry.databaseReadiness() } returns blocked
        val result = DailyPulseWidgetUpdater.updateNow(
            context, manager, intArrayOf(92), coordinator = coordinator,
            entryPointProvider = { entry },
            maskFactory = { mask },
            viewFactory = { _, _, _ -> error("Blocked database must not read financial state") },
        )
        assertThat(result).isEqualTo(UpdateResult.COMMITTED)
        assertThat(commits).hasSize(2)
        assertThat(commits.last().layoutId).isEqualTo(R.layout.widget_storage_unavailable)
        verify(exactly = 0) { entry.localWidgetLedger() }
    }

    @Test
    fun `real Room widget snapshot excludes foreign and own shared rows in both A and B sessions`() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(context, NotePayDatabase::class.java)
            .addCallback(NotePayDatabase.LEDGER_CONTROL_CREATE_CALLBACK)
            .build()
        try {
            val authority = LedgerAuthority(db, Dispatchers.IO)
            val actorA = UUID.randomUUID()
            val actorB = UUID.randomUUID()
            val fixture = listOf(
                Triple(1L, "LOCAL", "Personal"),
                Triple(2L, "ACCOUNT:$actorA", "Synthetic A"),
                Triple(3L, "ACCOUNT:$actorB", "Synthetic B"),
                Triple(4L, "QUARANTINE", "Unknown"),
            )
            for ((id, scope, name) in fixture) {
                db.walletDao().upsert(WalletEntity(
                    id = id, scopeKey = scope, name = name, initialBalanceCents = id * 100L,
                    iconKey = "cash", colorKey = "primary", createdAt = 1L,
                    isShared = scope.startsWith("ACCOUNT:"), remoteId = "synthetic-$id".takeIf { scope.startsWith("ACCOUNT:") },
                    syncStatus = if (scope.startsWith("ACCOUNT:")) "SYNCED" else "LOCAL_ONLY",
                    sharedRole = "OWNER".takeIf { scope.startsWith("ACCOUNT:") },
                ))
                db.transactionDao().upsert(TransactionEntity(
                    id = id, scopeKey = scope, amountCents = id * 100L, type = "EXPENSE", category = "OTHER",
                    note = name, occurredAt = 500L, walletId = id, createdAt = 500L,
                ))
            }
            val ledger = LocalWidgetLedger(db, authority, TransactionMapper(), WalletMapper())
            val permitA = authority.open(authority.beginBoundary(), LedgerAuthority.VerifiedActor(actorA, "synthetic-token-a"))
            val a = ledger.read(permitA, 0L, 1000L)
            assertThat(a.wallets.map { it.id }).containsExactly(1L)
            assertThat(a.transactions.map { it.amount.amountInCents }).containsExactly(100L)
            assertThat(a.dates).hasSize(1)
            val permitB = authority.open(authority.beginBoundary(), LedgerAuthority.VerifiedActor(actorB, "synthetic-token-b"))
            assertFailsWith<IllegalStateException> { ledger.read(permitA, 0L, 1000L) }
            val b = ledger.read(permitB, 0L, 1000L)
            assertThat(b.wallets.map { it.id }).containsExactly(1L)
            assertThat(b.transactions.map { it.amount.amountInCents }).containsExactly(100L)
            authority.beginBoundary()
            assertThat(ledger.currentPermit()).isNull()
            assertFailsWith<IllegalStateException> { ledger.read(permitB, 0L, 1000L) }
        } finally {
            db.close()
        }
    }

    @Test
    fun `spent glance stale permit after building financial views publishes mask not stale content`() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val manager = mockk<AppWidgetManager>(relaxed = true)
        val commits = mutableListOf<RemoteViews>()
        every { manager.updateAppWidget(any<Int>(), any<RemoteViews>()) } answers { commits.add(secondArg()) }
        val entry = createSpentGlanceEntryPoint(createWallet(1L, "Synthetic"), flowOf(createSummary(12, 123L)), flowOf(false))
        val ledger = entry.localWidgetLedger()
        val original = checkNotNull(ledger.currentPermit())
        val next = mockk<LedgerAuthority.Permit>()
        var current = original
        every { ledger.currentPermit() } answers { current }
        val financial = mockk<RemoteViews>()
        val mask = mockk<RemoteViews>()
        WidgetUpdateHelper.updateSpentGlanceWidgetsNow(
            context, manager, intArrayOf(93), coordinator = WidgetUpdateCoordinator(),
            entryPointProvider = { entry },
            viewFactory = { _, _ -> current = next; financial },
            maskFactory = { mask },
        )
        assertThat(commits).containsExactly(mask)
        assertThat(commits).doesNotContain(financial)
    }

    private fun createSpentGlanceEntryPoint(
        wallet: Wallet,
        summaryFlow: Flow<GetMonthlySummaryUseCase.Summary>,
        hiddenFlow: Flow<Boolean>,
    ): WidgetEntryPoint {
        val lease = mockk<LedgerAuthority.Permit>()
        val ledger = mockk<LocalWidgetLedger> {
            every { currentPermit() } returns lease
            coEvery { read(eq(lease), any(), any()) } coAnswers {
                val summary = summaryFlow.first()
                val txs = buildList {
                    if (summary.totalExpense.amountInCents > 0L) add(Transaction(
                        amount = summary.totalExpense, type = TransactionType.EXPENSE, category = Category.OTHER,
                        note = "Synthetic widget expense", occurredAt = Instant.fromEpochMilliseconds(1L), walletId = wallet.id,
                    ))
                    if (summary.totalIncome.amountInCents > 0L) add(Transaction(
                        amount = summary.totalIncome, type = TransactionType.INCOME, category = Category.DEFAULT_INCOME,
                        note = "Synthetic widget income", occurredAt = Instant.fromEpochMilliseconds(1L), walletId = wallet.id,
                    ))
                }
                LocalWidgetLedger.Snapshot(listOf(wallet), txs, txs.map { it.occurredAt })
            }
        }
        val budgetStore = mockk<BudgetSettingsStore>(relaxed = true) {
            every { settings } returns flowOf(BudgetSettings(monthlyBudgetCents = 0L))
        }
        val settingsStore = mockk<AppSettingsDataStore>(relaxed = true) {
            every { homeBalanceHidden } returns hiddenFlow
        }
        return mockk<WidgetEntryPoint>(relaxed = true) {
            every { databaseReadiness() } returns mockk<DatabaseReadiness> {
                coEvery { ensureReady() } returns true
            }
            every { localWidgetLedger() } returns ledger
            every { budgetSettingsStore() } returns budgetStore
            every { appSettingsDataStore() } returns settingsStore
        }
    }

    private fun createDailyPulseEntryPoint(
        hiddenFlow: Flow<Boolean>,
    ): WidgetEntryPoint {
        val lease = mockk<LedgerAuthority.Permit>()
        val ledger = mockk<LocalWidgetLedger> {
            every { currentPermit() } returns lease
            coEvery { read(eq(lease), any(), any()) } returns LocalWidgetLedger.Snapshot(emptyList(), emptyList(), emptyList())
        }
        val rateRepo = mockk<CurrencyRateRepository>(relaxed = true) {
            every { readCachedSnapshot() } returns CurrencyRateSnapshot(
                baseCode = "VND",
                rates = mapOf("VND" to BigDecimal.ONE),
                lastUpdatedUtc = "",
                nextUpdateEpochSeconds = 0L,
                isOfflineFallback = true,
            )
        }
        val settingsStore = mockk<AppSettingsDataStore>(relaxed = true) {
            every { homeBalanceHidden } returns hiddenFlow
        }
        return mockk<WidgetEntryPoint>(relaxed = true) {
            every { databaseReadiness() } returns mockk<DatabaseReadiness> {
                coEvery { ensureReady() } returns true
            }
            every { localWidgetLedger() } returns ledger
            every { currencyRateRepository() } returns rateRepo
            every { appSettingsDataStore() } returns settingsStore
        }
    }
}
