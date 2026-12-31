package com.notepay.core.navigation

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.notepay.R
import com.notepay.core.designsystem.feedback.FeedbackDuration
import com.notepay.core.designsystem.feedback.FeedbackSnackbarHost
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.core.designsystem.theme.NotePayTheme
import kotlinx.coroutines.CoroutineScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DestinationFeedbackLifetimeTest {
    @get:Rule
    val compose = createComposeRule()

    private lateinit var state: SnackbarHostState
    private lateinit var lifetime: DestinationFeedbackLifetime
    private lateinit var scope: CoroutineScope
    private val closeLabel get() = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.action_close)

    @Test
    fun stayingOnDestinationDismissesPrimaryThenShowsGenuineWarning() {
        setHost()
        showSequence()
        compose.onNodeWithText(PRIMARY).assertIsDisplayed()

        compose.onNodeWithContentDescription(closeLabel).performClick()
        compose.onNodeWithText(WARNING).assertIsDisplayed()
        compose.onNodeWithText(PRIMARY).assertDoesNotExist()
        compose.onNodeWithContentDescription(closeLabel).performClick()
        compose.runOnIdle { assertNull(state.currentSnackbarData) }
    }

    @Test
    fun stayingOnDestinationCanPerformPrimaryActionWithoutWarning() {
        setHost()
        var actionCount = 0
        showSequence { actionCount++ }
        compose.onNodeWithText(PRIMARY).assertIsDisplayed()

        compose.onNodeWithText(VIEW).performClick()
        compose.runOnIdle {
            assertEquals(1, actionCount)
            assertNull(state.currentSnackbarData)
        }
        compose.onNodeWithText(WARNING).assertDoesNotExist()
    }

    @Test
    fun leavingAndReturningToSameEntryCancelsPriorActionAndWarning() {
        setHost()
        var oldActionCount = 0
        showSequence { oldActionCount++ }
        compose.onNodeWithText(PRIMARY).assertIsDisplayed()

        compose.runOnIdle {
            val staleData = checkNotNull(state.currentSnackbarData)
            // Same destination identity can be observed again; each actual
            // listener callback invalidates its previous visit and job.
            lifetime.destinationChanged()
            lifetime.destinationChanged()
            staleData.performAction()
        }
        compose.runOnIdle {
            assertEquals(0, oldActionCount)
            assertNull(state.currentSnackbarData)
        }
        compose.onNodeWithText(PRIMARY).assertDoesNotExist()
        compose.onNodeWithText(WARNING).assertDoesNotExist()

        var freshActionCount = 0
        compose.runOnIdle {
            lifetime.showAfterReturn(
                scope = scope,
                primary = primary("New confirmation") { freshActionCount++ },
                awaitDestination = { true },
                isDestinationCurrent = { true },
            )
        }
        compose.onNodeWithText("New confirmation").assertIsDisplayed()
        compose.onNodeWithText(VIEW).performClick()
        compose.runOnIdle {
            assertEquals(1, freshActionCount)
            assertEquals(0, oldActionCount)
            assertNull(state.currentSnackbarData)
        }
        compose.onNodeWithText(WARNING).assertDoesNotExist()
    }

    private fun setHost() {
        compose.setContent {
            val actualHost = remember { SnackbarHostState() }
            val actualLifetime = remember(actualHost) { DestinationFeedbackLifetime(actualHost) }
            val actualScope = rememberCoroutineScope()
            SideEffect {
                state = actualHost
                lifetime = actualLifetime
                scope = actualScope
            }
            NotePayTheme(darkTheme = false) { FeedbackSnackbarHost(actualHost) }
        }
    }

    private fun showSequence(onAction: () -> Unit = {}) {
        compose.runOnIdle {
            lifetime.showAfterReturn(
                scope = scope,
                primary = primary(PRIMARY, onAction),
                followUp = UiFeedback(
                    message = WARNING,
                    type = FeedbackType.Warning,
                    duration = FeedbackDuration.Indefinite,
                ),
                awaitDestination = { true },
                isDestinationCurrent = { true },
            )
        }
    }

    private fun primary(message: String, onAction: () -> Unit) = UiFeedback(
        message = message,
        type = FeedbackType.Success,
        actionLabel = VIEW,
        duration = FeedbackDuration.Indefinite,
        onAction = onAction,
    )

    private companion object {
        const val PRIMARY = "Synthetic saved transaction"
        const val WARNING = "Synthetic budget threshold warning"
        const val VIEW = "View synthetic transaction"
    }
}
