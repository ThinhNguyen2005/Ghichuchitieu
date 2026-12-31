package com.notepay.core.navigation

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.notepay.R
import com.notepay.core.designsystem.theme.NotePayTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DatabaseRecoveryScreenTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun blockedScreenExplainsSafeNextStepAndOffersRetry() {
        var retries = 0
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        composeRule.setContent {
            NotePayTheme {
                DatabaseRecoveryScreen(checking = false, onRetry = { retries++ })
            }
        }
        composeRule.onNodeWithText(context.getString(R.string.storage_unavailable_title)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.storage_unavailable_message)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.storage_retry)).performClick()
        composeRule.runOnIdle { assertEquals(1, retries) }
    }
}
