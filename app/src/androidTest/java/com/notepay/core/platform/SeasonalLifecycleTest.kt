package com.notepay.core.platform

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.map
import kotlinx.datetime.TimeZone
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SeasonalLifecycleTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun stoppedActivityUnsubscribesAndResumesWithFreshDateWithoutRecreation() {
        val activity = composeRule.activity
        val now = AtomicReference(Instant.parse("2026-12-19T16:59:59Z"))
        val starts = AtomicInteger()
        val stops = AtomicInteger()
        val refreshes = callbackFlow<Unit> {
            starts.incrementAndGet()
            trySend(Unit)
            awaitClose { stops.incrementAndGet() }
        }
        val clock = object : Clock {
            override fun now(): Instant = now.get()
        }
        val dates = observeSeasonalDates(refreshes, clock, TimeZone.of("Asia/Ho_Chi_Minh")).map { it.toString() }
        composeRule.setContent {
            val date by dates.collectAsStateWithLifecycle(initialValue = "")
            Text(date)
        }
        composeRule.waitUntil(timeoutMillis = 5_000) { starts.get() == 1 }
        composeRule.onNodeWithText("2026-12-19").assertExists()

        composeRule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        composeRule.waitUntil(timeoutMillis = 5_000) { stops.get() == 1 }
        now.set(Instant.parse("2026-12-19T17:01:00Z"))

        composeRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        composeRule.waitUntil(timeoutMillis = 5_000) { starts.get() == 2 }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodes(androidx.compose.ui.test.hasText("2026-12-20"))
                .fetchSemanticsNodes().isNotEmpty()
        }
        assertSame(activity, composeRule.activity)
    }
}
