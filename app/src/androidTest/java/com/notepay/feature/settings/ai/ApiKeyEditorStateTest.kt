package com.notepay.feature.settings.ai

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.notepay.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ApiKeyEditorStateTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun actualCredentialFieldRestoresNeitherUnsavedSecretNorRevealPreference() {
        val restoration = StateRestorationTester(composeRule)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val persisted = "synthetic-persisted-value"
        val unconfirmed = "synthetic-unconfirmed-edit"
        val savedKey = mutableStateOf<String?>(null)
        lateinit var editor: ApiKeyEditorState
        lateinit var registry: SaveableStateRegistry
        restoration.setContent {
            editor = rememberApiKeyEditorState()
            registry = checkNotNull(LocalSaveableStateRegistry.current)
            ApiKeyInputField(
                apiKeyInput = editor.input(savedKey.value),
                isApiKeyVisible = editor.isVisible,
                onApiKeyChange = editor::edit,
                onToggleVisibility = editor::toggleVisibility,
                onClearKey = { editor.edit("") },
                onPasteFromClipboard = {},
            )
        }
        composeRule.runOnIdle {
            assertEquals("", editor.input(savedKey.value))
            savedKey.value = persisted
        }
        composeRule.onNode(hasSetTextAction()).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        composeRule.onNode(hasSetTextAction()).performTextReplacement(unconfirmed)
        composeRule.onNodeWithContentDescription(context.getString(R.string.cd_show_api_key)).performClick()
        composeRule.onNode(hasSetTextAction()).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        composeRule.runOnIdle {
            assertEquals(unconfirmed, editor.input(savedKey.value))
            assertTrue(editor.isVisible)
            // Inspect the actual registry with synthetic values, including the field's own save providers.
            val serialized = registry.performSave().toString()
            assertFalse(serialized.contains(unconfirmed))
            assertFalse(serialized.contains(persisted))
        }

        restoration.emulateSavedInstanceStateRestore()
        composeRule.onNode(hasSetTextAction()).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        composeRule.onNodeWithContentDescription(context.getString(R.string.cd_show_api_key)).assertExists()
        composeRule.runOnIdle {
            assertFalse(editor.isVisible)
            assertEquals(persisted, editor.input(savedKey.value))
        }
        composeRule.onNodeWithContentDescription(context.getString(R.string.action_delete)).performClick()
        composeRule.runOnIdle {
            // A delayed observation of the previous secure value cannot resurrect a clear.
            assertEquals("", editor.input(savedKey.value))
            savedKey.value = null
        }
        restoration.emulateSavedInstanceStateRestore()
        composeRule.runOnIdle {
            assertFalse(editor.isVisible)
            assertEquals("", editor.input(savedKey.value))
        }
    }

    @Test
    fun actualFieldDismissAndReopenDropsLocalInputAndReveal() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val show = mutableStateOf(true)
        lateinit var editor: ApiKeyEditorState
        composeRule.setContent {
            if (show.value) {
                editor = rememberApiKeyEditorState()
                ApiKeyInputField(
                    apiKeyInput = editor.input("synthetic-stored"),
                    isApiKeyVisible = editor.isVisible,
                    onApiKeyChange = editor::edit,
                    onToggleVisibility = editor::toggleVisibility,
                    onClearKey = { editor.edit("") },
                    onPasteFromClipboard = {},
                )
            }
        }
        composeRule.onNode(hasSetTextAction()).performTextReplacement("synthetic-edit")
        composeRule.onNodeWithContentDescription(context.getString(R.string.cd_show_api_key)).performClick()
        composeRule.runOnIdle { assertTrue(editor.isVisible); show.value = false }
        composeRule.onNode(hasSetTextAction()).assertDoesNotExist()
        composeRule.runOnIdle { show.value = true }
        composeRule.onNode(hasSetTextAction()).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        composeRule.runOnIdle {
            assertEquals("synthetic-stored", editor.input("synthetic-stored"))
            assertFalse(editor.isVisible)
        }
    }
}
