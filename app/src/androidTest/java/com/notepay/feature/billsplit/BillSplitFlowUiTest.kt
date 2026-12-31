package com.notepay.feature.billsplit

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.notepay.R
import com.notepay.core.designsystem.formatter.MoneyFormatter
import com.notepay.core.designsystem.theme.NotePayTheme
import com.notepay.domain.model.Category
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.money.Money
import com.notepay.feature.billsplit.main.sheet.BillSplitCreateSheet
import kotlin.math.abs
import kotlin.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    /**
     * Exercises the real production dialog with the real OS density/font configuration.
     * CI repeats this method after changing the emulator settings, not LocalDensity.
     */
    @Test
    fun productionDialog_keepsMoneyStatusAndSaveReachableAtActualViewport() {
        val arguments = InstrumentationRegistry.getArguments()
        val expectedWidth = arguments.getString("expectedWidthDp")?.toInt()
        val expectedFont = arguments.getString("expectedFontScale")?.toFloat()
        var width = 0
        var fontScale = 0f
        var parentId = -1L
        var saved = emptyList<Pair<String, Long>>()
        composeRule.setContent {
            val config = LocalConfiguration.current
            width = config.screenWidthDp
            fontScale = config.fontScale
            NotePayTheme(darkTheme = false, reduceMotion = true) {
                Box(Modifier.fillMaxSize().testTag("actual_bill_split_host"))
                BillSplitCreateSheet(
                    recentTransactions = listOf(
                        sampleTransactions.first().copy(amount = Money.fromMajorUnit(123_456_789_012L)),
                        sampleTransactions.last(),
                    ),
                    onConfirm = { id, entries ->
                        parentId = id
                        saved = entries
                    },
                    onDismiss = {},
                )
            }
        }
        composeRule.runOnIdle {
            if (expectedWidth != null) {
                assertTrue("Expected actual width $expectedWidth dp, got $width dp", abs(width - expectedWidth) <= 2)
            }
            if (expectedFont != null) {
                assertEquals("Expected system font scale", expectedFont, fontScale, 0.01f)
            }
        }
        if (expectedFont != null) assertEquals(expectedFont, composeRule.density.fontScale, 0.01f)
        val host = composeRule.onNodeWithTag("actual_bill_split_host").fetchSemanticsNode()
        assertTrue(
            "Actual host width does not match configured width: ${host.size.width}px, $width dp",
            abs(host.size.width - with(composeRule.density) { width.dp.toPx() }) <= 4f,
        )

        val transactionLabel = "Lẩu tối"
        composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).performScrollToNode(hasText(transactionLabel, substring = true))
        composeRule.onNodeWithText(transactionLabel, substring = true).assertIsDisplayed().performTouchInput { click() }
        composeRule.onNodeWithText(context.getString(R.string.billsplit_continue))
            .assertIsDisplayed().assertHasClickAction().performTouchInput { click() }

        val remaining = context.getString(
            R.string.billsplit_status_remaining_format,
            MoneyFormatter.format(Money.fromMajorUnit(123_456_789_012L)),
        )
        val saveLabel = context.getString(R.string.billsplit_save_invoice_split)
        assertStatusAboveSave(remaining, saveLabel)
        val fieldLabel = context.getString(R.string.billsplit_person_name)
        composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).performScrollToNode(hasText(fieldLabel))
        composeRule.onNodeWithText(fieldLabel).performTextInput("Minh")
        composeRule.onNodeWithContentDescription(context.getString(R.string.billsplit_add_person))
            .assertIsDisplayed().performTouchInput { click() }
        val amountLabel = context.getString(R.string.billsplit_person_amount)
        composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
            .performScrollToNode(hasText(amountLabel))
        val amountField = composeRule.onNodeWithText(amountLabel)
        amountField.performTextReplacement("999999999999")
        val over = context.getString(
            R.string.billsplit_status_over_format,
            MoneyFormatter.format(Money.fromMajorUnit(876_543_210_987L)),
        )
        assertStatusAboveSave(over, saveLabel)
        composeRule.onNodeWithText(saveLabel).assertIsNotEnabled()
        amountField.performTextReplacement("123456789012")
        amountField.performImeAction()

        val exact = context.getString(R.string.billsplit_status_exact)
        assertStatusAboveSave(exact, saveLabel)
        val save = composeRule.onNodeWithText(saveLabel).assertIsDisplayed().assertHasClickAction()
        val saveNode = save.fetchSemanticsNode()
        val saveBounds = saveNode.boundsInRoot
        assertTrue("Save CTA is clipped", saveBounds.height >= with(composeRule.density) { 48.dp.toPx() } - 2f)
        assertTrue("Save CTA is clipped horizontally", saveBounds.width >= saveNode.size.width - 2f)
        save.performTouchInput { click() }
        composeRule.runOnIdle {
            assertEquals(77L, parentId)
            assertEquals(listOf("Minh" to 12_345_678_901_200L), saved)
        }
    }

    @Test
    fun intentionallyEllipsizedText_isRejectedByLayoutAssertion() {
        val label = "Long financial status 123.456.789.012 đ"
        composeRule.setContent {
            NotePayTheme(darkTheme = false) {
                Text(
                    text = label,
                    modifier = Modifier.width(48.dp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        val failure = runCatching { assertFullTextVisible(label) }.exceptionOrNull()
        assertTrue(
            "Expected layout assertion to reject actual truncation, got $failure",
            failure is AssertionError &&
                (failure.message.orEmpty().contains("Exceeded max lines") ||
                    failure.message.orEmpty().contains("Ellipsized text")),
        )
    }

    private fun assertStatusAboveSave(statusLabel: String, saveLabel: String) {
        assertFullTextVisible(statusLabel)
        assertFullTextVisible(saveLabel)
        val status = composeRule.onNodeWithText(statusLabel).fetchSemanticsNode().boundsInRoot
        val save = composeRule.onNodeWithText(saveLabel).fetchSemanticsNode().boundsInRoot
        assertTrue("Money status overlaps save CTA", status.bottom <= save.top + 2f)
    }

    private fun assertFullTextVisible(label: String) {
        val node = composeRule.onNodeWithText(label, useUnmergedTree = true)
            .assertIsDisplayed().fetchSemanticsNode()
        assertTrue("Text node clipped horizontally for $label", node.boundsInRoot.width >= node.size.width - 2f)
        assertTrue("Text node clipped vertically for $label", node.boundsInRoot.height >= node.size.height - 2f)
        val action = checkNotNull(node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action)
        val layouts = mutableListOf<TextLayoutResult>()
        composeRule.runOnIdle { assertTrue("No layout result for $label", action(layouts)) }
        assertTrue("Missing layout for $label", layouts.isNotEmpty())
        layouts.forEach { layout ->
            // Max-line truncation can also set didOverflowHeight; diagnose the
            // more specific truncation before checking the general height bound.
            assertFalse("Exceeded max lines for $label", layout.multiParagraph.didExceedMaxLines)
            assertTrue("Empty text layout for $label", layout.lineCount > 0)
            for (line in 0 until layout.lineCount) {
                assertFalse("Ellipsized text for $label", layout.isLineEllipsized(line))
            }
            assertFalse("Clipped height for $label", layout.didOverflowHeight)
            for (line in 0 until layout.lineCount) {
                val left = layout.getLineLeft(line)
                val right = layout.getLineRight(line)
                assertTrue(
                    "Clipped line for $label: line=$line, left=$left, right=$right, " +
                        "size=${layout.size}, paragraphWidth=${layout.multiParagraph.width}, " +
                        "constraints=${layout.layoutInput.constraints}",
                    left >= -2f && right <= layout.size.width + 2f,
                )
            }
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
