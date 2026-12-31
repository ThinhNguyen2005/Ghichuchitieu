package com.notepay.feature.billsplit

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.notepay.R
import com.notepay.core.designsystem.theme.NotePayTheme
import com.notepay.domain.model.Category
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.money.Money
import com.notepay.feature.billsplit.main.sheet.BillSplitCreateSheet
import kotlin.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BillSplitFlowUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private val sampleTransactions = listOf(
        Transaction(
            id = 77L,
            amount = Money.fromMajorUnit(90_000L),
            type = TransactionType.EXPENSE,
            category = Category.FOOD,
            note = "Lẩu tối",
            occurredAt = Instant.fromEpochMilliseconds(1_000L),
            walletId = 1L,
        ),
        Transaction(
            id = 88L,
            amount = Money.fromMajorUnit(120_000L),
            type = TransactionType.EXPENSE,
            category = Category.SHOPPING,
            note = "Đồ siêu thị",
            occurredAt = Instant.fromEpochMilliseconds(2_000L),
            walletId = 1L,
        ),
    )

    @Test
    fun includePayerEvenSplitRequiresStepOneSelectionAndDividesByThree() {
        var confirmedParentId = -1L
        var confirmedEntries: List<Pair<String, Long>> = emptyList()

        launchSheetAndAdvanceWithTwoDebtors(
            onConfirm = { parentId, entries ->
                confirmedParentId = parentId
                confirmedEntries = entries
            },
        )

        // Split including payer (90,000 / 3 = 30,000 each -> 3,000,000 cents each)
        composeRule.onNodeWithText(context.getString(R.string.billsplit_split_include_me))
            .performScrollTo()
            .performClick()

        composeRule.onNodeWithText(context.getString(R.string.billsplit_save_invoice_split))
            .performClick()

        assertEquals(77L, confirmedParentId)
        assertEquals(
            listOf("Minh" to 3_000_000L, "Lan" to 3_000_000L),
            confirmedEntries,
        )
    }

    @Test
    fun groupOnlyEvenSplitDividesAcrossDebtorsOnly() {
        var confirmedParentId = -1L
        var confirmedEntries: List<Pair<String, Long>> = emptyList()

        launchSheetAndAdvanceWithTwoDebtors(
            onConfirm = { parentId, entries ->
                confirmedParentId = parentId
                confirmedEntries = entries
            },
        )

        // Split group-only (90,000 / 2 = 45,000 each -> 4,500,000 cents each)
        composeRule.onNodeWithText(context.getString(R.string.billsplit_split_group_only))
            .performScrollTo()
            .performClick()

        composeRule.onNodeWithText(context.getString(R.string.billsplit_save_invoice_split))
            .performClick()

        assertEquals(77L, confirmedParentId)
        assertEquals(
            listOf("Minh" to 4_500_000L, "Lan" to 4_500_000L),
            confirmedEntries,
        )
    }

    @Test
    fun saveFailureKeepsEnteredAmountsAndAllowsRetry() {
        val saving = mutableStateOf(false)
        val saveError = mutableStateOf<Int?>(null)
        val submissions = mutableListOf<Pair<Long, List<Pair<String, Long>>>>()

        launchSheetAndAdvanceWithTwoDebtors(
            isSaving = { saving.value },
            saveError = { saveError.value },
            onConfirm = { parentId, entries ->
                submissions += parentId to entries
                saving.value = true
                saveError.value = null
            },
        )
        composeRule.onNodeWithText(context.getString(R.string.billsplit_split_include_me))
            .performScrollTo()
            .performClick()
        val save = composeRule.onNodeWithText(context.getString(R.string.billsplit_save_invoice_split))
        save.performClick()
        composeRule.onNodeWithText(context.getString(R.string.action_saving)).assertIsNotEnabled()

        composeRule.runOnIdle {
            assertEquals(1, submissions.size)
            saving.value = false
            saveError.value = R.string.feedback_bill_split_create_failed
        }
        composeRule.onNodeWithText(context.getString(R.string.feedback_bill_split_create_failed))
            .assertIsDisplayed()
        save.performClick()
        composeRule.runOnIdle {
            val expected = 77L to listOf("Minh" to 3_000_000L, "Lan" to 3_000_000L)
            assertEquals(listOf(expected, expected), submissions)
        }
    }

    private fun launchSheetAndAdvanceWithTwoDebtors(
        isSaving: () -> Boolean = { false },
        saveError: () -> Int? = { null },
        onConfirm: (Long, List<Pair<String, Long>>) -> Unit,
    ) {
        composeRule.setContent {
            NotePayTheme(darkTheme = false) {
                BillSplitCreateSheet(
                    recentTransactions = sampleTransactions,
                    onConfirm = onConfirm,
                    onDismiss = {},
                    isSaving = isSaving(),
                    saveError = saveError(),
                )
            }
        }

        val continueLabel = context.getString(R.string.billsplit_continue)
        composeRule.onNodeWithText(continueLabel).assertIsNotEnabled()

        // Step 1: pick the 90,000đ transaction explicitly among multiple expenses
        composeRule.onNodeWithText("Lẩu tối", substring = true)
            .performScrollTo()
            .performClick()
        composeRule.onNodeWithText(continueLabel).performClick()

        composeRule.onNodeWithText(context.getString(R.string.billsplit_add_participant))
            .assertIsDisplayed()

        // Step 2: add two participants
        val nameFieldLabel = context.getString(R.string.billsplit_person_name)
        val addPersonCd = context.getString(R.string.billsplit_add_person)
        composeRule.onNodeWithText(nameFieldLabel).performScrollTo().performTextInput("Minh")
        composeRule.onNodeWithContentDescription(addPersonCd).performScrollTo().performClick()
        composeRule.onNodeWithText(nameFieldLabel).performScrollTo().performTextInput("Lan")
        composeRule.onNodeWithContentDescription(addPersonCd).performScrollTo().performClick()
    }
}
