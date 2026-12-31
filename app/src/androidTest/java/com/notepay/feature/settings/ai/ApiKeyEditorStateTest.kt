package com.notepay.feature.settings.ai

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ApiKeyEditorStateTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun savedStateRestoresNeitherUnsavedSecretNorRevealPreference() {
        val restoration = StateRestorationTester(composeRule)
        val savedKey = mutableStateOf<String?>(null)
        lateinit var editor: ApiKeyEditorState
        restoration.setContent { editor = rememberApiKeyEditorState() }
        composeRule.runOnIdle {
            assertEquals("", editor.input(savedKey.value))
            savedKey.value = "synthetic-persisted-value"
            assertEquals("synthetic-persisted-value", editor.input(savedKey.value))
            editor.edit("synthetic-unconfirmed-edit")
            editor.toggleVisibility()
            assertTrue(editor.isVisible)
        }
        restoration.emulateSavedInstanceStateRestore()
        composeRule.runOnIdle {
            assertFalse(editor.isVisible)
            assertEquals("synthetic-persisted-value", editor.input(savedKey.value))
            editor.edit("")
            // Delayed observation of the prior secure value cannot overwrite a clear.
            assertEquals("", editor.input(savedKey.value))
            savedKey.value = null
        }
        restoration.emulateSavedInstanceStateRestore()
        composeRule.runOnIdle {
            assertFalse(editor.isVisible)
            assertEquals("", editor.input(savedKey.value))
        }
    }
}
