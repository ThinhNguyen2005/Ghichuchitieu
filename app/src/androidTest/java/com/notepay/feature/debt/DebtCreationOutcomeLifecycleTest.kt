package com.notepay.feature.debt

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.notepay.feature.debt.management.DebtUiEvent
import com.notepay.feature.debt.management.ObserveDebtCreationOutcome
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class DebtCreationOutcomeLifecycleTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun pausedScreenDoesNotAcknowledgeCommittedDraftUntilResumed() {
        lateinit var owner: ScreenOwner
        composeRule.runOnUiThread {
            owner = ScreenOwner()
            owner.registry.currentState = Lifecycle.State.STARTED
        }
        val pending = MutableStateFlow<DebtUiEvent.DebtCreated?>(null)
        val outcomes = pending.filterNotNull()
        val dismissals = AtomicInteger()
        val feedbacks = AtomicInteger()
        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                ObserveDebtCreationOutcome(
                    outcomes = outcomes,
                    onAcknowledge = { id ->
                        // A durable outcome must be acknowledged only after draft dismissal.
                        assertEquals(1, dismissals.get())
                        pending.compareAndSet(DebtUiEvent.DebtCreated(id), null)
                    },
                    onDismissDraft = { dismissals.incrementAndGet() },
                    onViewDebt = {},
                    onFeedback = {
                        feedbacks.incrementAndGet()
                        true
                    },
                )
            }
        }
        composeRule.runOnIdle {
            pending.value = DebtUiEvent.DebtCreated(321L)
        }
        composeRule.waitForIdle()
        assertEquals(0, dismissals.get())
        assertEquals(0, feedbacks.get())
        assertNotNull(pending.value)

        composeRule.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        composeRule.waitUntil(timeoutMillis = 5_000) { feedbacks.get() == 1 }
        assertEquals(1, dismissals.get())
        assertNull(pending.value)
        composeRule.runOnIdle {
            owner.registry.currentState = Lifecycle.State.STARTED
            owner.registry.currentState = Lifecycle.State.RESUMED
        }
        composeRule.waitForIdle()
        assertEquals(1, dismissals.get())
        assertEquals(1, feedbacks.get())
        composeRule.runOnIdle { owner.registry.currentState = Lifecycle.State.DESTROYED }
    }

    @Test
    fun lateSuccessAcknowledgesAWithoutClosingNewDraftB() {
        val pending = MutableStateFlow<DebtUiEvent.DebtCreated?>(null)
        val outcomes = pending.filterNotNull()
        val active = androidx.compose.runtime.mutableStateOf("A")
        val dismissals = AtomicInteger()
        val feedbacks = AtomicInteger()
        composeRule.setContent {
            ObserveDebtCreationOutcome(
                outcomes = outcomes,
                activeDraftId = active.value,
                onAcknowledge = { id -> pending.compareAndSet(DebtUiEvent.DebtCreated(id, "A"), null) },
                onDismissDraft = { dismissals.incrementAndGet() },
                onViewDebt = {},
                onFeedback = { feedbacks.incrementAndGet(); true },
            )
        }
        composeRule.runOnIdle { active.value = "B" }
        composeRule.runOnIdle { pending.value = DebtUiEvent.DebtCreated(321L, "A") }
        composeRule.waitUntil(timeoutMillis = 5_000) { feedbacks.get() == 1 }
        assertNull(pending.value)
        assertEquals(0, dismissals.get())
    }

    private class ScreenOwner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }
}
