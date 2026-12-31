package com.notepay.core.designsystem.effect

import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.notepay.R
import com.notepay.core.designsystem.component.effect.FirefliesBackground
import com.notepay.core.designsystem.component.effect.ProvideAmbientMotionState
import com.notepay.core.designsystem.component.effect.rememberAmbientAnimationActive
import com.notepay.core.designsystem.feedback.FeedbackDuration
import com.notepay.core.designsystem.feedback.FeedbackSnackbarHost
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.core.designsystem.feedback.showFeedback
import com.notepay.core.designsystem.theme.NotePayTheme
import com.notepay.feature.home.component.AnimatedStreakBadge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AmbientMotionLifecycleTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun providerKeepsSingleObserverAcrossRecompositionsAndRemovesOnDispose() {
        val owner = createLifecycleOwner(Lifecycle.Event.ON_CREATE)
        var readCalls = 0
        var mounted by mutableStateOf(true)
        var recompositionTick by mutableIntStateOf(0)
        var lastActive: Boolean? = null

        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                if (mounted) {
                    ProvideAmbientMotionState(
                        readReducedMotion = {
                            readCalls++
                            false
                        },
                    ) {
                        val active = rememberAmbientAnimationActive()
                        lastActive = active
                        Text(text = "tick=$recompositionTick active=$active")
                    }
                }
            }
        }

        composeRule.runOnIdle {
            assertEquals(1, owner.countingLifecycle.activeObservers)
            assertEquals(1, owner.countingLifecycle.addCalls)
            assertEquals(0, owner.countingLifecycle.removeCalls)
            assertEquals(1, readCalls)
            assertEquals(false, lastActive)
        }

        repeat(10) {
            composeRule.runOnUiThread { recompositionTick++ }
            composeRule.waitForIdle()
        }

        composeRule.runOnIdle {
            assertEquals(1, owner.countingLifecycle.activeObservers)
            assertEquals(1, owner.countingLifecycle.addCalls)
            assertEquals(0, owner.countingLifecycle.removeCalls)
            assertEquals(1, readCalls)
        }

        dispatchAndWait(owner, Lifecycle.Event.ON_START)
        composeRule.runOnIdle {
            assertEquals(true, lastActive)
            assertEquals(1, owner.countingLifecycle.activeObservers)
            assertEquals(2, readCalls)
        }

        dispatchAndWait(owner, Lifecycle.Event.ON_RESUME)
        composeRule.runOnIdle {
            assertEquals(true, lastActive)
            assertEquals(1, owner.countingLifecycle.activeObservers)
            assertEquals(3, readCalls)
        }

        composeRule.runOnUiThread { mounted = false }
        composeRule.runOnIdle {
            assertEquals(0, owner.countingLifecycle.activeObservers)
            assertEquals(1, owner.countingLifecycle.removeCalls)
        }
    }

    @Test
    fun multipleConsumersShareSingleObserverAndSettingsRead() {
        val owner = createLifecycleOwner(
            Lifecycle.Event.ON_CREATE,
            Lifecycle.Event.ON_START,
            Lifecycle.Event.ON_RESUME,
        )
        var readCalls = 0
        var mounted by mutableStateOf(true)
        var recompositionTick by mutableIntStateOf(0)
        val observedStates = BooleanArray(5)

        composeRule.setContent {
            NotePayTheme(darkTheme = false) {
                CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                    if (mounted) {
                        ProvideAmbientMotionState(
                            readReducedMotion = {
                                readCalls++
                                false
                            },
                        ) {
                            Column {
                                FirefliesBackground(modifier = Modifier.size(64.dp))
                                repeat(observedStates.size) { index ->
                                    observedStates[index] = rememberAmbientAnimationActive()
                                }
                                Text(text = "consumers=$recompositionTick")
                            }
                        }
                    }
                }
            }
        }

        composeRule.runOnIdle {
            assertEquals(1, owner.countingLifecycle.activeObservers)
            assertEquals(1, owner.countingLifecycle.addCalls)
            assertEquals(1, readCalls)
            assertTrue(observedStates.all { it })
        }

        repeat(5) {
            composeRule.runOnUiThread { recompositionTick++ }
            composeRule.waitForIdle()
        }

        composeRule.runOnIdle {
            assertEquals(1, owner.countingLifecycle.activeObservers)
            assertEquals(1, readCalls)
        }

        composeRule.runOnUiThread { mounted = false }
        composeRule.runOnIdle {
            assertEquals(0, owner.countingLifecycle.activeObservers)
            assertEquals(1, owner.countingLifecycle.removeCalls)
        }
    }

    @Test
    fun nestedOwnerHasIndependentGateAndDisposesOnlyItsObserver() {
        val parent = createLifecycleOwner(
            Lifecycle.Event.ON_CREATE,
            Lifecycle.Event.ON_START,
            Lifecycle.Event.ON_RESUME,
        )
        val child = createLifecycleOwner(Lifecycle.Event.ON_CREATE)
        var mounted by mutableStateOf(true)
        var reducedMotionSetting = false
        var readCalls = 0
        var parentActive: Boolean? = null
        var childActive: Boolean? = null

        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides parent) {
                ProvideAmbientMotionState(
                    readReducedMotion = {
                        readCalls++
                        reducedMotionSetting
                    },
                ) {
                    Column {
                        parentActive = rememberAmbientAnimationActive()
                        Text(text = "parent=$parentActive")
                        if (mounted) {
                            CompositionLocalProvider(LocalLifecycleOwner provides child) {
                                childActive = rememberAmbientAnimationActive()
                                Text(text = "child=$childActive")
                            }
                        }
                    }
                }
            }
        }

        composeRule.runOnIdle {
            assertEquals(true, parentActive)
            assertEquals(false, childActive)
            assertEquals(1, parent.countingLifecycle.activeObservers)
            assertEquals(1, child.countingLifecycle.activeObservers)
            assertEquals(2, readCalls)
        }
        dispatchAndWait(child, Lifecycle.Event.ON_START)
        composeRule.runOnIdle {
            assertEquals(true, childActive)
            assertEquals(true, parentActive)
        }
        dispatchAndWait(child, Lifecycle.Event.ON_RESUME)
        reducedMotionSetting = true
        dispatchAndWait(child, Lifecycle.Event.ON_PAUSE)
        dispatchAndWait(child, Lifecycle.Event.ON_RESUME)
        composeRule.runOnIdle { assertEquals(false, childActive) }
        reducedMotionSetting = false
        dispatchAndWait(child, Lifecycle.Event.ON_PAUSE)
        dispatchAndWait(child, Lifecycle.Event.ON_RESUME)
        composeRule.runOnIdle { assertEquals(true, childActive) }
        dispatchAndWait(child, Lifecycle.Event.ON_STOP)
        composeRule.runOnIdle {
            assertEquals(false, childActive)
            assertEquals(true, parentActive)
            assertEquals(1, parent.countingLifecycle.addCalls)
            assertEquals(1, child.countingLifecycle.addCalls)
        }
        composeRule.runOnUiThread { mounted = false }
        composeRule.runOnIdle {
            assertEquals(0, child.countingLifecycle.activeObservers)
            assertEquals(1, child.countingLifecycle.removeCalls)
            assertEquals(1, parent.countingLifecycle.activeObservers)
            assertEquals(0, parent.countingLifecycle.removeCalls)
        }
    }

    @Test
    fun motionGateFlipsFalseBelowStartedAndRestoresOnStartAndResume() {
        val owner = createLifecycleOwner(Lifecycle.Event.ON_CREATE)
        var mounted by mutableStateOf(true)
        var lastActive: Boolean? = null

        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                if (mounted) {
                    ProvideAmbientMotionState(readReducedMotion = { false }) {
                        lastActive = rememberAmbientAnimationActive()
                        Text(text = "active=$lastActive")
                    }
                }
            }
        }

        composeRule.runOnIdle { assertEquals(false, lastActive) }

        dispatchAndWait(owner, Lifecycle.Event.ON_START)
        composeRule.runOnIdle { assertEquals(true, lastActive) }

        dispatchAndWait(owner, Lifecycle.Event.ON_RESUME)
        composeRule.runOnIdle { assertEquals(true, lastActive) }

        // PAUSE keeps lifecycle at STARTED (e.g., visible multi-window pane).
        dispatchAndWait(owner, Lifecycle.Event.ON_PAUSE)
        composeRule.runOnIdle { assertEquals(true, lastActive) }

        dispatchAndWait(owner, Lifecycle.Event.ON_STOP)
        composeRule.runOnIdle { assertEquals(false, lastActive) }

        dispatchAndWait(owner, Lifecycle.Event.ON_START)
        composeRule.runOnIdle { assertEquals(true, lastActive) }

        dispatchAndWait(owner, Lifecycle.Event.ON_RESUME)
        composeRule.runOnIdle { assertEquals(true, lastActive) }

        dispatchAndWait(owner, Lifecycle.Event.ON_STOP)
        composeRule.runOnIdle { assertEquals(false, lastActive) }

        composeRule.runOnUiThread { mounted = false }
        composeRule.runOnIdle {
            assertEquals(0, owner.countingLifecycle.activeObservers)
        }
    }

    @Test
    fun reducedMotionSettingChangeIsPickedUpOnResumeWithoutRecreation() {
        val owner = createLifecycleOwner(
            Lifecycle.Event.ON_CREATE,
            Lifecycle.Event.ON_START,
            Lifecycle.Event.ON_RESUME,
        )
        var reducedMotionSetting = false
        var readCalls = 0
        var recompositionTick by mutableIntStateOf(0)
        var lastActive: Boolean? = null

        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                ProvideAmbientMotionState(
                    readReducedMotion = {
                        readCalls++
                        reducedMotionSetting
                    },
                ) {
                    lastActive = rememberAmbientAnimationActive()
                    Text(text = "tick=$recompositionTick active=$lastActive")
                }
            }
        }

        composeRule.runOnIdle {
            assertEquals(true, lastActive)
            assertEquals(1, readCalls)
        }

        // Changing the external setting without a lifecycle event must not poll on recomposition.
        reducedMotionSetting = true
        composeRule.runOnUiThread { recompositionTick++ }
        composeRule.runOnIdle {
            assertEquals(true, lastActive)
            assertEquals(1, readCalls)
        }

        // Returning via ON_RESUME (e.g., overlay or split-screen Settings) picks up the new value.
        dispatchAndWait(owner, Lifecycle.Event.ON_PAUSE)
        dispatchAndWait(owner, Lifecycle.Event.ON_RESUME)
        composeRule.runOnIdle {
            assertEquals(false, lastActive)
            assertEquals(2, readCalls)
        }

        // Turning animations back on and returning from STOPPED restores motion cleanly.
        reducedMotionSetting = false
        dispatchAndWait(owner, Lifecycle.Event.ON_PAUSE)
        dispatchAndWait(owner, Lifecycle.Event.ON_STOP)
        composeRule.runOnIdle { assertEquals(false, lastActive) }

        dispatchAndWait(owner, Lifecycle.Event.ON_START)
        dispatchAndWait(owner, Lifecycle.Event.ON_RESUME)
        composeRule.runOnIdle {
            assertEquals(true, lastActive)
            assertTrue(readCalls >= 3)
            assertEquals(1, owner.countingLifecycle.activeObservers)
        }
    }

    @Test
    fun unprovidedFallbackUsesSingleObserverAndCleansUpOnDispose() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val systemReducedMotion = runCatching {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            ) == 0f
        }.getOrDefault(false)
        val owner = createLifecycleOwner(
            Lifecycle.Event.ON_CREATE,
            Lifecycle.Event.ON_START,
            Lifecycle.Event.ON_RESUME,
        )
        var mounted by mutableStateOf(true)
        var recompositionTick by mutableIntStateOf(0)
        var lastActive: Boolean? = null

        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                if (mounted) {
                    lastActive = rememberAmbientAnimationActive()
                    Text(text = "fallback=$recompositionTick active=$lastActive")
                }
            }
        }

        composeRule.runOnIdle {
            assertEquals(1, owner.countingLifecycle.activeObservers)
            assertEquals(1, owner.countingLifecycle.addCalls)
            assertEquals(!systemReducedMotion, lastActive)
        }

        repeat(5) {
            composeRule.runOnUiThread { recompositionTick++ }
            composeRule.waitForIdle()
        }

        composeRule.runOnIdle {
            assertEquals(1, owner.countingLifecycle.activeObservers)
        }

        dispatchAndWait(owner, Lifecycle.Event.ON_STOP)
        composeRule.runOnIdle {
            assertFalse(lastActive ?: true)
        }

        dispatchAndWait(owner, Lifecycle.Event.ON_START)
        dispatchAndWait(owner, Lifecycle.Event.ON_RESUME)
        composeRule.runOnIdle {
            assertEquals(!systemReducedMotion, lastActive)
        }

        composeRule.runOnUiThread { mounted = false }
        composeRule.runOnIdle {
            assertEquals(0, owner.countingLifecycle.activeObservers)
            assertEquals(1, owner.countingLifecycle.removeCalls)
        }
    }

    @Test
    fun staticFallbacksRemainRenderedAndUsableWhenMotionDisabled() {
        val owner = createLifecycleOwner(
            Lifecycle.Event.ON_CREATE,
            Lifecycle.Event.ON_START,
            Lifecycle.Event.ON_RESUME,
        )
        var streakClicks = 0
        var retryClicks = 0
        var expectedStreakCd = ""
        val pendingMessage = "Sync pending"
        val retryLabel = "Retry"

        composeRule.setContent {
            NotePayTheme(darkTheme = false) {
                val streakDaysLabel = pluralStringResource(R.plurals.home_streak_days, 7, 7)
                val streakTitle = stringResource(R.string.home_streak_cd)
                expectedStreakCd = "$streakTitle: $streakDaysLabel"

                val snackbarHostState = remember { SnackbarHostState() }
                CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                    ProvideAmbientMotionState(readReducedMotion = { true }) {
                        Column {
                            FirefliesBackground(
                                modifier = Modifier
                                    .size(120.dp)
                                    .testTag("fireflies-bg"),
                            )
                            AnimatedStreakBadge(
                                streakDays = 7,
                                onClick = { streakClicks++ },
                            )
                            FeedbackSnackbarHost(hostState = snackbarHostState)
                        }
                    }
                }
                LaunchedEffect(snackbarHostState) {
                    snackbarHostState.showFeedback(
                        UiFeedback(
                            message = pendingMessage,
                            actionLabel = retryLabel,
                            type = FeedbackType.Pending,
                            duration = FeedbackDuration.Indefinite,
                            onAction = { retryClicks++ },
                        ),
                    )
                }
            }
        }

        composeRule.waitForIdle()

        composeRule.onNodeWithTag("fireflies-bg")
            .assertIsDisplayed()
            .assertWidthIsAtLeast(1.dp)
            .assertHeightIsAtLeast(1.dp)

        composeRule.onNodeWithContentDescription(expectedStreakCd)
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
            .performClick()

        composeRule.onNodeWithText(pendingMessage).assertIsDisplayed()
        composeRule.onNodeWithText(retryLabel)
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
            .performClick()

        composeRule.waitUntil(timeoutMillis = 3_000) { retryClicks == 1 }
        composeRule.runOnIdle {
            assertEquals(1, streakClicks)
            assertEquals(1, retryClicks)
        }

        // Moving to STOPPED keeps the static UI intact and usable.
        dispatchAndWait(owner, Lifecycle.Event.ON_STOP)
        composeRule.onNodeWithTag("fireflies-bg").assertIsDisplayed()
        composeRule.onNodeWithContentDescription(expectedStreakCd)
            .assertIsDisplayed()
            .performClick()

        composeRule.runOnIdle {
            assertEquals(2, streakClicks)
        }
    }

    private fun createLifecycleOwner(vararg initialEvents: Lifecycle.Event): CountingLifecycleOwner {
        lateinit var owner: CountingLifecycleOwner
        composeRule.runOnUiThread {
            owner = CountingLifecycleOwner()
            initialEvents.forEach { event -> owner.dispatch(event) }
        }
        return owner
    }

    private fun dispatchAndWait(owner: CountingLifecycleOwner, event: Lifecycle.Event) {
        composeRule.runOnUiThread { owner.dispatch(event) }
        composeRule.waitForIdle()
    }
}

private class CountingLifecycleOwner : LifecycleOwner {
    private val registry = LifecycleRegistry(this)
    val countingLifecycle = CountingLifecycle(registry)

    override val lifecycle: Lifecycle
        get() = countingLifecycle

    fun dispatch(event: Lifecycle.Event) {
        registry.handleLifecycleEvent(event)
    }
}

private class CountingLifecycle(
    private val delegate: LifecycleRegistry,
) : Lifecycle() {
    var activeObservers: Int = 0
        private set
    var addCalls: Int = 0
        private set
    var removeCalls: Int = 0
        private set

    private val trackedObservers = mutableSetOf<LifecycleObserver>()

    override val currentState: State
        get() = delegate.currentState

    override fun addObserver(observer: LifecycleObserver) {
        addCalls++
        if (trackedObservers.add(observer)) {
            activeObservers++
        }
        delegate.addObserver(observer)
    }

    override fun removeObserver(observer: LifecycleObserver) {
        removeCalls++
        if (trackedObservers.remove(observer)) {
            activeObservers--
        }
        delegate.removeObserver(observer)
    }
}
