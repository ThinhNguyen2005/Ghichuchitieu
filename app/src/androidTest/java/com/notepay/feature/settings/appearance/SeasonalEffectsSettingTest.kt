package com.notepay.feature.settings.appearance

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.notepay.R
import com.notepay.core.designsystem.theme.NotePayTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SeasonalEffectsSettingTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun seasonalSettingIsOneNamedSwitchAndItsRowTogglesState() {
        val enabled = mutableStateOf(true)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val label = context.getString(R.string.appearance_seasonal_themes_title)
        val switchRole = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)

        composeRule.setContent {
            NotePayTheme(darkTheme = false, seasonalThemesEnabled = false) {
                SeasonalEffectsSetting(
                    enabled = enabled.value,
                    onEnabledChange = { enabled.value = it },
                )
            }
        }

        composeRule.onAllNodes(switchRole).assertCountEquals(1)
        composeRule.onNodeWithText(label)
            .assert(switchRole)
            .assertHeightIsAtLeast(48.dp)
            .assertIsOn()
            .performClick()
        composeRule.onNodeWithText(label).assertIsOff().performClick()
        composeRule.onNodeWithText(label).assertIsOn()
    }
}
