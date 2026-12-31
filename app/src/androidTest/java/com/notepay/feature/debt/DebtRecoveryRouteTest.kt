package com.notepay.feature.debt

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.notepay.R
import com.notepay.core.designsystem.theme.NotePayTheme
import com.notepay.domain.model.DebtRecoveryRecord
import com.notepay.domain.model.LocalDebtReviewMetadata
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
        var addRequests = 0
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
                    onAddClick = { addRequests++ }, onClosePane = {},
                    onLocalReviewExport = { error("Account-only history must not offer local export") },
                )
            }
        }
        val list = composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
        val title = context.getString(R.string.debt_recovery_title)
        val explanation = context.getString(R.string.debt_recovery_explanation)
        list.performScrollToNode(hasText(title))
        composeRule.onNodeWithText(title).assertIsDisplayed()
        composeRule.onNodeWithText(explanation).assertExists()
        composeRule.onNodeWithText(context.getString(R.string.debt_review_export_account_unavailable)).assertExists()
        composeRule.onNodeWithText(context.getString(R.string.debt_review_export_action)).assertDoesNotExist()
        list.performScrollToNode(hasText("Verified historical owner"))
        composeRule.onNodeWithText("Verified historical owner").assertIsDisplayed().assertHasNoClickAction()
        val addAction = context.getString(R.string.debt_action_add)
        val addButton = hasText(addAction) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
        list.performScrollToNode(addButton)
        composeRule.onNode(addButton)
            .assertIsDisplayed().assertIsEnabled()
            .assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
            .performTouchInput { click() }
        composeRule.runOnIdle { org.junit.Assert.assertEquals(1, addRequests) }
    }
    @Test
    fun onlyLocalReviewOffersExplicitNonRestorableMetadataAction() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        var requests = 0
        composeRule.setContent {
            NotePayTheme {
                DebtManagementContent(
                    uiState = DebtUiState(
                        isLoading = false,
                        recoveryRecords = listOf(DebtRecoveryRecord(1L, null, 1L, false)),
                        reviewMetadata = LocalDebtReviewMetadata(1L, 1L, 0L, 0L),
                    ),
                    isSearchActive = false, isTwoPane = false, selectedDebtId = null,
                    onBack = {}, onToggleSearch = {}, onSearchQueryChange = {},
                    onTabSelected = {}, onToggleUnsettled = {}, onDebtClick = {},
                    onAddClick = {}, onClosePane = {},
                    onLocalReviewExport = { requests++ },
                )
            }
        }
        val list = composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
        val warning = context.getString(R.string.debt_review_export_warning)
        val action = context.getString(R.string.debt_review_export_action)
        list.performScrollToNode(hasText(warning))
        composeRule.onNodeWithText(warning).assertIsDisplayed()
        list.performScrollToNode(hasText(action))
        composeRule.onNodeWithText(action).assertIsDisplayed().performClick()
        composeRule.runOnIdle { org.junit.Assert.assertEquals(1, requests) }
    }
    @Test
    fun unknownOnlyShowsAggregateReviewAndAllowsAddAndCountsExport() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        var exports = 0
        var adds = 0
        composeRule.setContent {
            NotePayTheme {
                DebtManagementContent(
                    uiState = DebtUiState(
                        isLoading = false,
                        reviewMetadata = LocalDebtReviewMetadata(0L, 0L, 2L, 3L),
                    ),
                    isSearchActive = false, isTwoPane = false, selectedDebtId = null,
                    onBack = {}, onToggleSearch = {}, onSearchQueryChange = {},
                    onTabSelected = {}, onToggleUnsettled = {}, onDebtClick = { error("Unknown has no row") },
                    onAddClick = { adds++ }, onClosePane = {},
                    onLocalReviewExport = { exports++ },
                )
            }
        }
        val list = composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
        val heading = context.getString(R.string.debt_recovery_title)
        val counts = context.getString(R.string.debt_review_export_unknown_counts, 2L, 3L)
        val action = context.getString(R.string.debt_review_export_action)
        list.performScrollToNode(hasText(heading))
        composeRule.onNodeWithText(heading).assertIsDisplayed()
        list.performScrollToNode(hasText(counts))
        composeRule.onNodeWithText(counts).assertIsDisplayed().assertHasNoClickAction()
        list.performScrollToNode(hasText(action))
        composeRule.onNodeWithText(action).assertIsDisplayed().performClick()
        val addAction = context.getString(R.string.debt_action_add)
        val addButton = hasText(addAction) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
        list.performScrollToNode(addButton)
        composeRule.onNode(addButton)
            .assertIsDisplayed().assertIsEnabled()
            .assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
            .performTouchInput { click() }
        composeRule.runOnIdle {
            org.junit.Assert.assertEquals(1, exports)
            org.junit.Assert.assertEquals(1, adds)
        }
    }
}
