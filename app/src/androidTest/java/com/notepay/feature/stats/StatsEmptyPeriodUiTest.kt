package com.notepay.feature.stats

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.notepay.R
import com.notepay.core.designsystem.theme.NotePayTheme
import com.notepay.domain.analytics.StatsRange
import com.notepay.domain.analytics.periodFor
import com.notepay.feature.stats.main.StatsEmptyState
import com.notepay.feature.stats.main.StatsUiState
import kotlinx.datetime.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StatsEmptyPeriodUiTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun boundedEmptyScreenAllowsAllAndDoesNotClaimEntireLedgerIsEmpty() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val selected = mutableListOf<StatsRange>()
        composeRule.setContent {
            NotePayTheme(darkTheme = false, reduceMotion = true) {
                StatsEmptyState(
                    state = StatsUiState(
                        currentPeriod = periodFor(LocalDate(2026, 9, 15), StatsRange.MONTH),
                        isCurrentMonth = true,
                        isLatestPeriod = true,
                        isLoading = false,
                        hasAnyTransactions = false,
                    ),
                    onPreviousMonth = {},
                    onNextMonth = {},
                    onSelectRange = { selected.add(it) },
                )
            }
        }

        composeRule.onNodeWithText(context.getString(R.string.stats_empty)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.stats_empty_description)).assertDoesNotExist()
        composeRule.onNodeWithText(context.getString(R.string.stats_range_all))
            .assertIsDisplayed()
            .performClick()
        composeRule.runOnIdle { assertEquals(listOf(StatsRange.ALL), selected) }
    }
}
