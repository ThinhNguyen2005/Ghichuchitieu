package com.notepay.feature.debt

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.notepay.R
import com.notepay.core.designsystem.theme.NotePayTheme
import com.notepay.domain.model.DebtRecoveryRecord
import com.notepay.feature.debt.management.DebtManagementContent
import com.notepay.feature.debt.management.DebtUiState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DebtRecoveryRouteTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun recoveryHistoryIsNotOrdinaryEmptyOrActionableDebt() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        composeRule.setContent {
            NotePayTheme {
                DebtManagementContent(
                    uiState = DebtUiState(
                        isLoading = false,
                        recoveryRecords = listOf(DebtRecoveryRecord(1L, "Verified historical owner", 2L, true)),
                    ),
                    isSearchActive = false,
                    isTwoPane = false,
                    selectedDebtId = null,
                    onBack = {}, onToggleSearch = {}, onSearchQueryChange = {},
                    onTabSelected = {}, onToggleUnsettled = {}, onDebtClick = { error("Recovery row must not open mutation") },
                    onAddClick = {}, onClosePane = {},
                )
            }
        }
        val list = composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
        val title = context.getString(R.string.debt_recovery_title)
        val explanation = context.getString(R.string.debt_recovery_explanation)
        list.performScrollToNode(hasText(title))
        composeRule.onNodeWithText(title).assertIsDisplayed()
        composeRule.onNodeWithText(explanation).assertExists()
        list.performScrollToNode(hasText("Verified historical owner"))
        composeRule.onNodeWithText("Verified historical owner").assertIsDisplayed().assertHasNoClickAction()
    }
}
