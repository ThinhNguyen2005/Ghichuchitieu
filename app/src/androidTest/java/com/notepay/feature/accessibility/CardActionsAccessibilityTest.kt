package com.notepay.feature.accessibility

import android.content.Context
import android.content.res.Configuration
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.notepay.R
import com.notepay.core.designsystem.component.dialog.ConfirmDeleteDialog
import com.notepay.core.designsystem.formatter.MoneyFormatter
import com.notepay.core.designsystem.theme.NotePayTheme
import com.notepay.domain.model.AuthUser
import com.notepay.domain.model.BillSplit
import com.notepay.domain.money.Money
import com.notepay.feature.billsplit.main.BillSplitItemState
import com.notepay.feature.billsplit.main.detail.DebtorHistoryItemCard
import com.notepay.feature.billsplit.main.detail.TransferDetailsCopyCard
import com.notepay.feature.utilities.UserProfileHeaderCard
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class CardActionsAccessibilityTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val button = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)

    @Test
    fun profileVietnamese_loadingAndAccountRoles() = checkProfile("vi")

    @Test
    fun profileEnglish_loadingAndAccountRoles() = checkProfile("en")

    @Test
    fun transferVietnamese_oneActionPerField() = checkCopy("vi")

    @Test
    fun transferEnglish_oneActionPerField() = checkCopy("en")

    @Test
    fun historyVietnamese_deleteRequiresConfirmation() = checkDelete("vi")

    @Test
    fun historyEnglish_deleteRequiresConfirmation() = checkDelete("en")

    private fun checkProfile(language: String) {
        val context = localizedContext(language)
        val clicks = AtomicInteger()
        val user = mutableStateOf<AuthUser?>(null)
        val loading = mutableStateOf(true)
        composeRule.setContent {
            LocalizedTheme(context) {
                UserProfileHeaderCard(user.value, loading.value, { clicks.incrementAndGet() })
            }
        }
        val loadingState = SemanticsMatcher.expectValue(
            SemanticsProperties.StateDescription,
            context.getString(R.string.auth_signing_in),
        )
        composeRule.onNode(button and loadingState).assertIsNotEnabled()
        assertEquals(0, clicks.get())

        composeRule.runOnIdle { loading.value = false }
        val signIn = composeRule.onNode(button and actionLabel(context.getString(R.string.auth_sign_in_with_google)))
        assertTouchTarget(signIn)
        composeRule.onAllNodes(hasClickAction(), useUnmergedTree = true).assertCountEquals(1)
        signIn.performClick()
        assertEquals(1, clicks.get())

        composeRule.runOnIdle { user.value = AuthUser("synthetic-user", displayName = "Synthetic account") }
        val details = composeRule.onNode(button and actionLabel(context.getString(R.string.auth_details_title)))
        assertTouchTarget(details)
        composeRule.onAllNodes(hasClickAction(), useUnmergedTree = true).assertCountEquals(1)
        details.performClick()
        assertEquals(2, clicks.get())
    }

    private fun checkCopy(language: String) {
        val context = localizedContext(language)
        val feedbackCount = AtomicInteger()
        composeRule.setContent {
            LocalizedTheme(context) {
                TransferDetailsCopyCard(
                    bankName = "Synthetic bank",
                    accountNumber = "000123",
                    accountName = "Synthetic account",
                    amountStr = "12,000",
                    amountRaw = "12000",
                    memoCode = "TEST-MEMO",
                    onFeedback = { feedbackCount.incrementAndGet() },
                )
            }
        }
        composeRule.onAllNodes(hasClickAction(), useUnmergedTree = true).assertCountEquals(5)
        val resources = listOf(
            R.string.transfer_bank,
            R.string.transfer_account_number,
            R.string.transfer_account_name,
            R.string.transfer_amount,
            R.string.transfer_memo,
        )
        val nodes = resources.map { resource ->
            val label = context.getString(R.string.copy_field_action_format, context.getString(resource))
            composeRule.onNode(button and actionLabel(label)).also(::assertTouchTarget)
        }

        nodes.first().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { feedbackCount.get() == 1 }
        tabUntilFocused(nodes[0])
        keyboardPress(KeyEvent.KEYCODE_TAB)
        nodes[1].assertIsFocused()
        keyboardPress(KeyEvent.KEYCODE_ENTER)
        composeRule.waitUntil(timeoutMillis = 5_000) { feedbackCount.get() == 2 }
        nodes.drop(2).forEachIndexed { index, node ->
            node.performSemanticsAction(SemanticsActions.OnClick)
            composeRule.waitUntil(timeoutMillis = 5_000) { feedbackCount.get() == index + 3 }
        }
        composeRule.waitForIdle()
        assertEquals(5, feedbackCount.get())
    }

    private fun checkDelete(language: String) {
        val context = localizedContext(language)
        val deleteCount = AtomicInteger()
        val requestCount = AtomicInteger()
        val confirmingId = mutableStateOf<Long?>(null)
        val split = BillSplit(
            id = 5L, transactionId = 7L, debtorName = "Synthetic debtor", amount = Money(2_000_000L),
            memoCode = "TEST-5", createdAt = Instant.fromEpochMilliseconds(1_000L),
        )
        val item = BillSplitItemState(split = split, parentTransaction = null)
        val itemName = "${context.getString(R.string.debt_transaction_fallback)} • ${MoneyFormatter.format(split.amount)}"
        composeRule.setContent {
            LocalizedTheme(context) {
                Column {
                    DebtorHistoryItemCard(item) {
                        requestCount.incrementAndGet()
                        confirmingId.value = split.id
                    }
                    if (confirmingId.value == split.id) {
                        ConfirmDeleteDialog(
                            title = stringResource(R.string.confirm_delete_bill_title),
                            itemName = itemName,
                            onConfirm = {
                                if (confirmingId.value == split.id) {
                                    confirmingId.value = null
                                    deleteCount.incrementAndGet()
                                }
                            },
                            onDismiss = { if (confirmingId.value == split.id) confirmingId.value = null },
                        )
                    }
                }
            }
        }
        val label = context.getString(
            R.string.billsplit_history_delete_format,
            context.getString(R.string.debt_transaction_fallback),
            MoneyFormatter.format(split.amount),
        )
        val delete = composeRule.onNode(button and hasContentDescription(label))
        assertTouchTarget(delete)
        composeRule.onAllNodes(hasClickAction(), useUnmergedTree = true).assertCountEquals(1)
        val activation = keyboardActivate(delete)
        val title = hasText(context.getString(R.string.confirm_delete_bill_title))
        try {
            composeRule.waitUntil(timeoutMillis = 3_000) {
                requestCount.get() >= 1 &&
                    composeRule.onAllNodes(title).fetchSemanticsNodes().size == 1 &&
                    composeRule.onNode(title).isDisplayed()
            }
        } catch (failure: ComposeTimeoutException) {
            throw AssertionError(
                "One real Enter: $activation, requestCount=${requestCount.get()}, dialog not ready",
                failure,
            )
        }
        assertEquals(1, requestCount.get())
        composeRule.onNode(title).assertIsDisplayed()
        assertEquals(0, deleteCount.get())
        composeRule.onNodeWithText(
            context.getString(R.string.dialog_delete_confirm_format, itemName),
        ).assertIsDisplayed()
        val cancel = composeRule.onNode(button and hasClickAction() and hasText(context.getString(R.string.action_cancel)))
        assertTouchTarget(cancel)
        cancel.performClick()
        assertEquals(0, deleteCount.get())

        delete.performSemanticsAction(SemanticsActions.OnClick)
        val confirm = composeRule.onNode(button and hasClickAction() and hasText(context.getString(R.string.action_delete)))
        assertTouchTarget(confirm)
        confirm.performClick()
        composeRule.waitForIdle()
        assertEquals(2, requestCount.get())
        assertEquals(1, deleteCount.get())
    }

    private fun keyboardActivate(node: SemanticsNodeInteraction): String {
        tabUntilFocused(node)
        val windowFocused = composeRule.runOnIdle { composeRule.activity.window.decorView.hasWindowFocus() }
        val nodeFocused = node.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Focused) == true
        assertTrue("Actual Android window focus before Enter", windowFocused)
        assertTrue("Actual semantics target focused before Enter", nodeFocused)
        node.assertIsFocused()
        keyboardPress(KeyEvent.KEYCODE_ENTER)
        return "windowFocused=$windowFocused, nodeFocused=$nodeFocused"
    }

    private fun keyboardPress(keyCode: Int) {
        // Deliver Android key events so the window can actually leave touch-input mode.
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(keyCode)
        composeRule.waitForIdle()
    }

    private fun tabUntilFocused(node: SemanticsNodeInteraction) {
        // Compose semantics focus alone need not mean this Activity owns actual
        // Android key delivery (e.g. the preceding window is still focused).
        try {
            composeRule.waitUntil(timeoutMillis = 3_000) {
                composeRule.runOnIdle { composeRule.activity.window.decorView.hasWindowFocus() }
            }
        } catch (failure: ComposeTimeoutException) {
            throw AssertionError("Actual Android Activity window not focused before Tab", failure)
        }
        repeat(8) {
            if (node.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Focused) == true) {
                node.assertIsFocused()
                return
            }
            keyboardPress(KeyEvent.KEYCODE_TAB)
        }
        node.assertIsFocused()
    }

    private fun actionLabel(label: String) = SemanticsMatcher("Action label: $label") {
        it.config.getOrNull(SemanticsActions.OnClick)?.label == label
    }

    private fun assertTouchTarget(node: SemanticsNodeInteraction) {
        node.assertIsDisplayed()
        val bounds = node.getUnclippedBoundsInRoot()
        assertTrue("width: ${bounds.width}", bounds.width >= 48.dp)
        assertTrue("height: ${bounds.height}", bounds.height >= 48.dp)
    }

    private fun localizedContext(language: String): Context {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val configuration = Configuration(context.resources.configuration)
        configuration.setLocale(Locale.forLanguageTag(language))
        return context.createConfigurationContext(configuration)
    }

    @Composable
    private fun LocalizedTheme(context: Context, content: @Composable () -> Unit) {
        NotePayTheme(
            darkTheme = false,
            appLanguage = context.resources.configuration.locales[0].language,
            reduceMotion = true,
        ) {
            CompositionLocalProvider(LocalResources provides context.resources, content = content)
        }
    }
}
