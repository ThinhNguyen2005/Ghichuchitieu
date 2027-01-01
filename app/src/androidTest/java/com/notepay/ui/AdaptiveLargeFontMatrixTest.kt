package com.notepay.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ReceiptLong
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kyant.backdrop.backdrops.emptyBackdrop
import com.notepay.R
import com.notepay.core.designsystem.adaptive.DetailPaneEmptyState
import com.notepay.core.designsystem.component.action.CreateNewActionCard
import com.notepay.core.designsystem.component.bar.GradientBottomActionBar
import com.notepay.core.designsystem.component.button.PrimaryActionButton
import com.notepay.core.designsystem.component.dialog.ConfirmDeleteDialog
import com.notepay.core.designsystem.component.feedback.EmptyStateWithAction
import com.notepay.core.designsystem.component.surface.AppSurfaceCard
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.NotePayStatusBanner
import com.notepay.core.designsystem.formatter.MoneyFormatter
import com.notepay.core.designsystem.theme.AppTheme
import com.notepay.core.designsystem.theme.NotePayTheme
import com.notepay.core.navigation.NotePayBottomBar
import com.notepay.core.navigation.NotePayNavigationRail
import com.notepay.core.navigation.Route
import com.notepay.core.platform.LocaleHelper
import com.notepay.domain.model.Debt
import com.notepay.domain.model.DebtPayment
import com.notepay.domain.model.DebtType
import com.notepay.domain.model.DebtWithHistory
import com.notepay.domain.money.Money
import com.notepay.feature.debt.management.component.DebtItemCard
import kotlin.math.abs
import kotlin.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Deterministic layout-invariant matrix for core NotePay primitives across font scales
 * (100%, 130%, 200%), Light/Dark themes, VI/EN locales, and compact/standard/wide widths.
 *
 * Uses structural bounds and touch-target assertions instead of fragile pixel diffs.
 * Companion golden-image rollout steps live in `docs/VISUAL_REGRESSION_PLAN.md`.
 */
@RunWith(AndroidJUnit4::class)
class AdaptiveLargeFontMatrixTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun primaryActionAndLongMoney_surviveWidthFontThemeLocaleMatrix() {
        val matrix = buildMatrix(widths = listOf(COMPACT_WIDTH, STANDARD_WIDTH))
        var config by mutableStateOf(matrix.first())
        var clicks = 0

        composeRule.setContent {
            AdaptiveMatrixHost(config = config) {
                AppSurfaceCard(
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(16.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            text = LONG_EXPENSE_VND,
                            style = AppTheme.typography.amountCard,
                            color = AppTheme.colors.error,
                            modifier = Modifier.testTag(TAG_AMOUNT_PRIMARY),
                        )
                        Text(
                            text = LONG_FOREIGN_USD,
                            style = AppTheme.typography.amountRow,
                            color = AppTheme.colors.textSecondary,
                            modifier = Modifier.testTag(TAG_AMOUNT_SECONDARY),
                        )
                        PrimaryActionButton(
                            text = stringResource(R.string.billsplit_save_invoice_split),
                            leadingIcon = Icons.Rounded.Check,
                            onClick = { clicks++ },
                        )
                    }
                }
            }
        }

        matrix.forEach { current ->
            config = current
            composeRule.waitForIdle()
            val label = current.label("primary_cta")
            val container = measuredContainer(current, label)
            val ctaLabel = localizedString(current.language, R.string.billsplit_save_invoice_split)
            val primaryAmount = composeRule.onNodeWithTag(TAG_AMOUNT_PRIMARY).assertIsDisplayed()
            val secondaryAmount = composeRule.onNodeWithTag(TAG_AMOUNT_SECONDARY).assertIsDisplayed()
            val ctaNode = composeRule.onNodeWithText(ctaLabel)
                .assertIsDisplayed()
                .assertHasClickAction()

            assertContainedIn(container, primaryAmount.fetchSemanticsNode(), "$label[amountVnd]")
            assertContainedIn(container, secondaryAmount.fetchSemanticsNode(), "$label[amountUsd]")
            assertContainedIn(container, ctaNode.fetchSemanticsNode(), "$label[cta]")
            assertNoTextOverflow(primaryAmount, "$label[amountVnd]")
            assertNoTextOverflow(secondaryAmount, "$label[amountUsd]")
            assertMinTouchTarget(ctaNode.fetchSemanticsNode(), "$label[cta]")
        }

        composeRule.onNodeWithText(localizedString(config.language, R.string.billsplit_save_invoice_split))
            .performClick()
        composeRule.runOnIdle { assertEquals(1, clicks) }
    }

    @Test
    fun debtCardAmounts_remainReadableAtLargeFontScales() {
        val date = Instant.fromEpochMilliseconds(0L)
        val item = DebtWithHistory(
            debt = Debt(
                id = 1L,
                personName = "Demo",
                type = DebtType.LEND,
                originalAmount = Money.fromMajorUnit(999_999_999_999L),
                createdAt = date,
            ),
            payments = listOf(
                DebtPayment(debtId = 1L, amount = Money.fromMajorUnit(400_000_000_000L), paidAt = date),
            ),
        )
        val amounts = mapOf(
            R.string.debt_card_remaining to item.remainingAmount,
            R.string.debt_card_paid to item.totalPaid,
            R.string.debt_card_total to item.debt.originalAmount,
        )
        val matrix = buildMatrix(widths = listOf(COMPACT_WIDTH, STANDARD_WIDTH)).filter { it.fontScale >= 1.3f }
        var config by mutableStateOf(matrix.first())
        composeRule.setContent {
            AdaptiveMatrixHost(config = config) {
                DebtItemCard(item = item, onClick = {}, modifier = Modifier.padding(horizontal = 16.dp))
            }
        }

        matrix.forEach { current ->
            config = current
            composeRule.waitForIdle()
            val label = current.label("debt_card")
            val container = measuredContainer(current, label)
            val localized = LocaleHelper.localizedContext(context, current.language)
            amounts.forEach { (resId, amount) ->
                val text = localized.getString(resId, MoneyFormatter.format(amount))
                val node = composeRule.onNodeWithText(text, useUnmergedTree = true).assertIsDisplayed()
                assertContainedIn(container, node.fetchSemanticsNode(), "$label[$resId]")
                assertNoTextOverflow(node, "$label[$resId]")
            }
        }
    }

    @Test
    fun actionCardAndHeroMoney_stayContainedAcrossMatrix() {
        val matrix = buildMatrix(widths = listOf(COMPACT_WIDTH, STANDARD_WIDTH))
        var config by mutableStateOf(matrix.first())

        composeRule.setContent {
            AdaptiveMatrixHost(config = config) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    AppSurfaceCard(
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(16.dp),
                    ) {
                        Text(
                            text = LONG_INCOME_VND,
                            style = AppTheme.typography.amountHero,
                            color = AppTheme.colors.success,
                            modifier = Modifier.testTag(TAG_AMOUNT_HERO),
                        )
                    }
                    CreateNewActionCard(
                        visible = true,
                        index = 0,
                        icon = Icons.AutoMirrored.Rounded.ReceiptLong,
                        title = stringResource(R.string.quick_add_expense_title),
                        description = stringResource(R.string.quick_add_expense_desc),
                        accentColor = AppTheme.colors.primary,
                        modifier = Modifier.testTag(TAG_ACTION_CARD),
                        onClick = {},
                    )
                }
            }
        }

        matrix.forEach { current ->
            config = current
            composeRule.waitForIdle()
            val label = current.label("action_card")
            val container = measuredContainer(current, label)
            val heroNode = composeRule.onNodeWithTag(TAG_AMOUNT_HERO).assertIsDisplayed()
            val cardNode = composeRule.onNodeWithTag(TAG_ACTION_CARD)
                .assertIsDisplayed()
                .assertHasClickAction()

            assertContainedIn(container, heroNode.fetchSemanticsNode(), "$label[heroMoney]")
            assertNoTextOverflow(heroNode, "$label[heroMoney]")
            assertContainedIn(container, cardNode.fetchSemanticsNode(), "$label[card]")
            assertMinTouchTarget(cardNode.fetchSemanticsNode(), "$label[card]")
        }
    }

    @Test
    fun statusBannersErrorAndOffline_meetTouchTargetsAcrossMatrix() {
        val matrix = buildMatrix(widths = listOf(COMPACT_WIDTH, STANDARD_WIDTH))
        var config by mutableStateOf(matrix.first())
        var retries = 0

        composeRule.setContent {
            AdaptiveMatrixHost(config = config) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    NotePayStatusBanner(
                        message = stringResource(R.string.error_transaction_load_failed),
                        type = FeedbackType.Error,
                        actionLabel = stringResource(R.string.action_retry),
                        onAction = { retries++ },
                        liveRegionMode = LiveRegionMode.Assertive,
                        modifier = Modifier.testTag(TAG_ERROR_BANNER),
                    )
                    NotePayStatusBanner(
                        message = stringResource(R.string.settings_ai_local_offline_title),
                        type = FeedbackType.Offline,
                        actionLabel = stringResource(R.string.action_retry_transaction_sync),
                        onAction = { retries++ },
                        liveRegionMode = LiveRegionMode.Polite,
                        modifier = Modifier.testTag(TAG_OFFLINE_BANNER),
                    )
                }
            }
        }

        matrix.forEach { current ->
            config = current
            composeRule.waitForIdle()
            val label = current.label("status_banner")
            val container = measuredContainer(current, label)
            val errorMsg = localizedString(current.language, R.string.error_transaction_load_failed)
            val retryText = localizedString(current.language, R.string.action_retry)
            val offlineMsg = localizedString(current.language, R.string.settings_ai_local_offline_title)
            val syncRetryText = localizedString(current.language, R.string.action_retry_transaction_sync)

            assertBannerInvariants(container, TAG_ERROR_BANNER, errorMsg, retryText, "$label[error]")
            assertBannerInvariants(container, TAG_OFFLINE_BANNER, offlineMsg, syncRetryText, "$label[offline]")
        }

        composeRule.onNodeWithText(localizedString(config.language, R.string.action_retry))
            .performClick()
        composeRule.runOnIdle { assertEquals(1, retries) }
    }

    @Test
    fun emptyAndLoadingStates_stayContainedWithValidTouchTargets() {
        val matrix = buildMatrix(widths = listOf(COMPACT_WIDTH, STANDARD_WIDTH))
        var config by mutableStateOf(matrix.first())

        composeRule.setContent {
            AdaptiveMatrixHost(config = config) {
                Box(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag(TAG_SCROLL_CONTENT),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        EmptyStateWithAction(
                            title = stringResource(R.string.home_empty_wallet_title),
                            description = stringResource(R.string.home_empty_wallet_desc),
                            actionLabel = stringResource(R.string.action_save),
                            onClick = {},
                            modifier = Modifier.testTag(TAG_EMPTY_STATE),
                        )
                        AppSurfaceCard(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag(TAG_LOADING_CARD),
                            contentPadding = PaddingValues(16.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(24.dp))
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        text = stringResource(R.string.stats_loading_title),
                                        style = AppTheme.typography.titleSmall,
                                        color = AppTheme.colors.textPrimary,
                                    )
                                    Text(
                                        text = stringResource(R.string.stats_loading_description),
                                        style = AppTheme.typography.bodySmall,
                                        color = AppTheme.colors.textSecondary,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        matrix.forEach { current ->
            config = current
            composeRule.waitForIdle()
            val label = current.label("empty_loading")
            measuredContainer(current, label)
            val saveLabel = localizedString(current.language, R.string.action_save)
            val loadingTitle = localizedString(current.language, R.string.stats_loading_title)

            val emptyNode = composeRule.onNodeWithTag(TAG_EMPTY_STATE).performScrollTo().assertIsDisplayed()
                .fetchSemanticsNode()
            val emptyRoot = composeRule.onNodeWithTag(TAG_SCROLL_CONTENT).fetchSemanticsNode()
            assertContainedIn(emptyRoot, emptyNode, "$label[empty]")
            assertMinTouchTarget(
                composeRule.onNodeWithText(saveLabel).performScrollTo().assertIsDisplayed()
                    .assertHasClickAction()
                    .fetchSemanticsNode(),
                "$label[emptyCta]",
                useTouchBounds = true,
            )
            val loadingNode = composeRule.onNodeWithTag(TAG_LOADING_CARD).performScrollTo().assertIsDisplayed()
                .fetchSemanticsNode()
            val loadingRoot = composeRule.onNodeWithTag(TAG_SCROLL_CONTENT).fetchSemanticsNode()
            assertContainedIn(loadingRoot, loadingNode, "$label[loading]")
            assertNoTextOverflow(
                composeRule.onNodeWithText(loadingTitle).performScrollTo(),
                "$label[loadingTitle]",
            )
        }
    }

    @Test
    fun bottomBarAndActionBar_doNotClipOrOverlapAmountAtCompactAndStandardWidths() {
        val matrix = buildMatrix(widths = listOf(COMPACT_WIDTH, STANDARD_WIDTH))
        var config by mutableStateOf(matrix.first())

        composeRule.setContent {
            AdaptiveMatrixHost(config = config) {
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    AppSurfaceCard(
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(16.dp),
                    ) {
                        Text(
                            text = LONG_EXPENSE_VND,
                            style = AppTheme.typography.amountCard,
                            color = AppTheme.colors.textPrimary,
                            modifier = Modifier.testTag(TAG_AMOUNT_PRIMARY),
                        )
                    }
                    GradientBottomActionBar(modifier = Modifier.testTag(TAG_BOTTOM_ACTION_BAR)) {
                        PrimaryActionButton(
                            text = stringResource(R.string.action_save_changes),
                            onClick = {},
                        )
                    }
                    Box(modifier = Modifier.fillMaxWidth()) {
                        NotePayBottomBar(
                            currentRoute = Route.Home.path,
                            selectedTabIndex = 0,
                            showQuickAddSheet = false,
                            useNavigationGlass = false,
                            reducedMotion = true,
                            backdrop = emptyBackdrop(),
                            onTabSelected = {},
                            onToggleQuickAdd = {},
                        )
                    }
                }
            }
        }

        matrix.forEach { current ->
            config = current
            composeRule.waitForIdle()
            val label = current.label("bottom_chrome")
            val container = measuredContainer(current, label)
            val amountNode = composeRule.onNodeWithTag(TAG_AMOUNT_PRIMARY).assertIsDisplayed()
                .fetchSemanticsNode()
            val actionBarNode = composeRule.onNodeWithTag(TAG_BOTTOM_ACTION_BAR).assertIsDisplayed()
                .fetchSemanticsNode()
            val fabCd = localizedString(current.language, R.string.quick_add_open_menu)
            val fabNode = composeRule.onNodeWithContentDescription(fabCd)
                .assertIsDisplayed()
                .assertHasClickAction()
                .fetchSemanticsNode()
            val tabs = composeRule.onAllNodes(tabRoleMatcher).fetchSemanticsNodes()

            assertEquals("$label: expected 4 bottom tabs", 4, tabs.size)
            assertContainedIn(container, amountNode, "$label[amount]")
            assertContainedIn(container, actionBarNode, "$label[actionBar]")
            assertContainedIn(container, fabNode, "$label[fab]")
            assertMinTouchTarget(fabNode, "$label[fab]")
            assertTrue(
                "$label: bottom action bar must not cover monetary amount",
                nodeBottom(amountNode) <= nodeTop(actionBarNode) + TOLERANCE_PX,
            )
            tabs.forEachIndexed { index, tab ->
                assertContainedIn(container, tab, "$label[tab$index]")
                assertMinTouchTarget(tab, "$label[tab$index]")
                assertTrue(
                    "$label[tab$index]: tab must not overlap FAB",
                    nodeRight(tab) <= nodeLeft(fabNode) + TOLERANCE_PX,
                )
            }
        }
    }

    @Test
    fun wideTabletLayoutAndNavigationRail_measureAt840DpWithoutClipping() {
        val configs = FONT_SCALES.flatMap { scale ->
            THEMES.flatMap { dark ->
                LANGUAGES.map { lang ->
                    MatrixConfig(width = WIDE_WIDTH, fontScale = scale, darkTheme = dark, language = lang)
                }
            }
        }
        var config by mutableStateOf(configs.first())

        composeRule.setContent {
            WideMatrixHost(config = config) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Box(modifier = Modifier.testTag(TAG_RAIL_CONTAINER)) {
                        NotePayNavigationRail(
                            currentRoute = Route.Home.path,
                            selectedTabIndex = 0,
                            useNavigationGlass = false,
                            reducedMotion = true,
                            backdrop = emptyBackdrop(),
                            onTabSelected = {},
                        )
                    }
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .testTag(TAG_TWO_PANE),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        AppSurfaceCard(
                            modifier = Modifier
                                .weight(1f)
                                .testTag(TAG_LEFT_PANE),
                            contentPadding = PaddingValues(16.dp),
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text(
                                    text = LONG_EXPENSE_VND,
                                    style = AppTheme.typography.amountCard,
                                    color = AppTheme.colors.error,
                                )
                                PrimaryActionButton(
                                    text = stringResource(R.string.billsplit_save_invoice_split),
                                    onClick = {},
                                )
                            }
                        }
                        DetailPaneEmptyState(
                            modifier = Modifier
                                .weight(1f)
                                .testTag(TAG_RIGHT_PANE),
                        )
                    }
                }
            }
        }

        configs.forEach { current ->
            config = current
            composeRule.waitForIdle()
            val label = current.label("wide_840dp")
            val container = measuredContainer(current, label)
            val leftPane = composeRule.onNodeWithTag(TAG_LEFT_PANE).fetchSemanticsNode()
            val rightPane = composeRule.onNodeWithTag(TAG_RIGHT_PANE).fetchSemanticsNode()
            val railContainer = composeRule.onNodeWithTag(TAG_RAIL_CONTAINER).fetchSemanticsNode()
            val tabs = composeRule.onAllNodes(tabRoleMatcher).fetchSemanticsNodes()

            assertEquals("$label: expected 4 rail tabs", 4, tabs.size)
            assertContainedIn(container, railContainer, "$label[rail]")
            assertContainedIn(container, leftPane, "$label[leftPane]")
            assertContainedIn(container, rightPane, "$label[rightPane]")
            assertTrue(
                "$label: panes must not overlap horizontally",
                nodeRight(leftPane) <= nodeLeft(rightPane) + TOLERANCE_PX,
            )
            tabs.forEachIndexed { index, tab ->
                assertContainedIn(railContainer, tab, "$label[railTab$index]")
                assertMinTouchTarget(tab, "$label[railTab$index]")
            }
        }
    }

    @Test
    fun confirmDeleteDialog_staysInteractiveAtMaxFontScaleAndDarkTheme() {
        var confirmed = false
        var dismissed = false
        val title = "Xác nhận xóa giao dịch dài"
        val itemName = "Ăn tối nhóm ($LONG_EXPENSE_VND)"

        composeRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density = baseDensity.density, fontScale = 2.0f),
            ) {
                NotePayTheme(
                    darkTheme = true,
                    appLanguage = LocaleHelper.LANG_VI,
                    reduceMotion = true,
                ) {
                    ConfirmDeleteDialog(
                        title = title,
                        itemName = itemName,
                        onConfirm = { confirmed = true },
                        onDismiss = { dismissed = true },
                    )
                }
            }
        }

        val confirmLabel = localizedString(LocaleHelper.LANG_VI, R.string.action_delete)
        val cancelLabel = localizedString(LocaleHelper.LANG_VI, R.string.action_cancel)
        composeRule.onNodeWithText(title).assertIsDisplayed()
        composeRule.onNodeWithText(cancelLabel).assertIsDisplayed().assertHasClickAction()
        val confirmNode = composeRule.onNodeWithText(confirmLabel)
            .assertIsDisplayed()
            .assertHasClickAction()

        assertMinTouchTarget(confirmNode.fetchSemanticsNode(), "delete_dialog[confirm]", useTouchBounds = true)
        confirmNode.performClick()
        composeRule.runOnIdle {
            assertTrue("Expected onConfirm to be invoked", confirmed)
            assertTrue("Expected onDismiss to be invoked", dismissed)
        }
    }

    @Composable
    private fun AdaptiveMatrixHost(
        config: MatrixConfig,
        content: @Composable () -> Unit,
    ) {
        val baseDensity = LocalDensity.current
        CompositionLocalProvider(
            LocalDensity provides Density(density = baseDensity.density, fontScale = config.fontScale),
        ) {
            NotePayTheme(
                darkTheme = config.darkTheme,
                appLanguage = config.language,
                reduceMotion = true,
            ) {
                Box(
                    modifier = Modifier
                        .width(config.width)
                        .testTag(TAG_CONTAINER),
                ) {
                    content()
                }
            }
        }
    }

    @Composable
    private fun WideMatrixHost(
        config: MatrixConfig,
        content: @Composable () -> Unit,
    ) {
        val baseDensity = LocalDensity.current
        CompositionLocalProvider(
            LocalDensity provides Density(density = baseDensity.density, fontScale = config.fontScale),
        ) {
            NotePayTheme(
                darkTheme = config.darkTheme,
                appLanguage = config.language,
                reduceMotion = true,
            ) {
                Box(modifier = Modifier.horizontalScroll(rememberScrollState())) {
                    Box(
                        modifier = Modifier
                            .requiredWidth(config.width)
                            .padding(vertical = 8.dp)
                            .testTag(TAG_CONTAINER),
                    ) {
                        content()
                    }
                }
            }
        }
    }

    private fun measuredContainer(config: MatrixConfig, label: String): SemanticsNode {
        val node = composeRule.onNodeWithTag(TAG_CONTAINER).fetchSemanticsNode()
        val expectedWidthPx = with(composeRule.density) { config.width.toPx() }
        assertTrue(
            "$label: expected measured width ${expectedWidthPx}px, got ${node.size.width}px",
            abs(node.size.width - expectedWidthPx) <= TOLERANCE_PX,
        )
        return node
    }

    private fun assertBannerInvariants(
        container: SemanticsNode,
        bannerTag: String,
        message: String,
        actionLabel: String,
        contextLabel: String,
    ) {
        val bannerNode = composeRule.onNodeWithTag(bannerTag).assertIsDisplayed().fetchSemanticsNode()
        val msgNode = composeRule.onNodeWithText(message).assertIsDisplayed()
        val actionNode = composeRule.onNodeWithText(actionLabel)
            .assertIsDisplayed()
            .assertHasClickAction()

        assertContainedIn(container, bannerNode, contextLabel)
        assertContainedIn(bannerNode, msgNode.fetchSemanticsNode(), "$contextLabel[message]")
        assertContainedIn(bannerNode, actionNode.fetchSemanticsNode(), "$contextLabel[action]")
        assertNoTextOverflow(msgNode, "$contextLabel[message]")
        assertMinTouchTarget(actionNode.fetchSemanticsNode(), "$contextLabel[action]")
    }

    private fun assertContainedIn(
        container: SemanticsNode,
        child: SemanticsNode,
        contextLabel: String,
    ) {
        val containerLeft = nodeLeft(container)
        val containerTop = nodeTop(container)
        val containerRight = nodeRight(container)
        val containerBottom = nodeBottom(container)

        val childLeft = nodeLeft(child)
        val childTop = nodeTop(child)
        val childRight = nodeRight(child)
        val childBottom = nodeBottom(child)

        assertTrue("$contextLabel: width must be > 0 (got ${child.size.width})", child.size.width > 0)
        assertTrue("$contextLabel: height must be > 0 (got ${child.size.height})", child.size.height > 0)
        assertTrue(
            "$contextLabel: clipped left (child=$childLeft < container=$containerLeft)",
            childLeft >= containerLeft - TOLERANCE_PX,
        )
        assertTrue(
            "$contextLabel: clipped top (child=$childTop < container=$containerTop)",
            childTop >= containerTop - TOLERANCE_PX,
        )
        assertTrue(
            "$contextLabel: clipped right (child=$childRight > container=$containerRight)",
            childRight <= containerRight + TOLERANCE_PX,
        )
        assertTrue(
            "$contextLabel: clipped bottom (child=$childBottom > container=$containerBottom)",
            childBottom <= containerBottom + TOLERANCE_PX,
        )
    }

    private fun assertMinTouchTarget(
        node: SemanticsNode,
        contextLabel: String,
        useTouchBounds: Boolean = false,
    ) {
        val minPx = with(composeRule.density) { MIN_TOUCH_TARGET.toPx() } - 1f
        val widthPx = if (useTouchBounds) node.touchBoundsInRoot.width else node.size.width.toFloat()
        val heightPx = if (useTouchBounds) node.touchBoundsInRoot.height else node.size.height.toFloat()
        assertTrue("$contextLabel: width ${widthPx}px < min 48dp (${minPx}px)", widthPx >= minPx)
        assertTrue("$contextLabel: height ${heightPx}px < min 48dp (${minPx}px)", heightPx >= minPx)
    }

    private fun assertNoTextOverflow(
        node: SemanticsNodeInteraction,
        contextLabel: String,
    ) {
        val layoutResults = mutableListOf<TextLayoutResult>()
        val action = node.fetchSemanticsNode().config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action
        assertTrue("$contextLabel: missing GetTextLayoutResult action", action != null)
        composeRule.runOnIdle {
            action?.invoke(layoutResults)
        }
        assertTrue("$contextLabel: empty TextLayoutResult", layoutResults.isNotEmpty())
        val result = layoutResults.first()
        val mp = result.multiParagraph
        val constraints = result.layoutInput.constraints
        // On wrap-content single-line Text, Compose sets multiParagraph.width = constraints.maxWidth
        // while shrinking size.width to intrinsic text width, causing raw didOverflowWidth false
        // positives. Check real rendered line bounds, height, maxLines, and ellipsization instead.
        assertFalse(
            "$contextLabel: exceeded maxLines (lines=${result.lineCount}, maxH=${constraints.maxHeight})",
            mp.didExceedMaxLines,
        )
        assertFalse(
            "$contextLabel: vertical overflow (size=${result.size}, mpHeight=${mp.height})",
            result.didOverflowHeight,
        )
        val ellipsizedLine = (0 until result.lineCount).firstOrNull { result.isLineEllipsized(it) }
        assertTrue(
            "$contextLabel: line $ellipsizedLine was unexpectedly ellipsized",
            ellipsizedLine == null,
        )
        val minLineLeft = (0 until result.lineCount).minOfOrNull { result.getLineLeft(it) } ?: 0f
        val maxLineRight = (0 until result.lineCount).maxOfOrNull { result.getLineRight(it) } ?: 0f
        val actualLineWidth = maxLineRight - minLineLeft
        assertTrue(
            "$contextLabel: horizontal glyph overflow (minLeft=$minLineLeft, maxRight=$maxLineRight, " +
                "actualW=$actualLineWidth, size=${result.size}, maxW=${constraints.maxWidth})",
            minLineLeft >= -TOLERANCE_PX &&
                maxLineRight <= result.size.width + TOLERANCE_PX &&
                actualLineWidth <= result.size.width + TOLERANCE_PX,
        )
        assertTrue(
            "$contextLabel: exceeds maxWidth constraint (sizeW=${result.size.width}, maxW=${constraints.maxWidth})",
            result.size.width <= constraints.maxWidth,
        )
    }

    private fun localizedString(language: String, @StringRes resId: Int): String =
        LocaleHelper.localizedContext(context, language).getString(resId)

    private fun nodeLeft(node: SemanticsNode): Float = node.positionInRoot.x

    private fun nodeTop(node: SemanticsNode): Float = node.positionInRoot.y

    private fun nodeRight(node: SemanticsNode): Float = node.positionInRoot.x + node.size.width

    private fun nodeBottom(node: SemanticsNode): Float = node.positionInRoot.y + node.size.height

    private fun buildMatrix(widths: List<Dp>): List<MatrixConfig> =
        widths.flatMap { width ->
            FONT_SCALES.flatMap { scale ->
                THEMES.flatMap { dark ->
                    LANGUAGES.map { lang ->
                        MatrixConfig(width = width, fontScale = scale, darkTheme = dark, language = lang)
                    }
                }
            }
        }

    private data class MatrixConfig(
        val width: Dp,
        val fontScale: Float,
        val darkTheme: Boolean,
        val language: String,
    ) {
        fun label(testName: String): String =
            "$testName(w=$width,font=$fontScale,dark=$darkTheme,lang=$language)"
    }

    companion object {
        private val COMPACT_WIDTH = 320.dp
        private val STANDARD_WIDTH = 411.dp
        private val WIDE_WIDTH = 840.dp
        private val MIN_TOUCH_TARGET = 48.dp
        private const val TOLERANCE_PX = 2f

        private val FONT_SCALES = listOf(1.0f, 1.3f, 2.0f)
        private val THEMES = listOf(false, true)
        private val LANGUAGES = listOf(LocaleHelper.LANG_VI, LocaleHelper.LANG_EN)

        private val tabRoleMatcher = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)

        private val LONG_EXPENSE_VND = MoneyFormatter.formatCustom(
            money = Money.fromMajorUnit(-999_999_999_999L),
            currencySymbol = "đ",
            symbolPosition = "after",
            thousandSeparator = "dot",
        )
        private val LONG_INCOME_VND = MoneyFormatter.formatCustom(
            money = Money.fromMajorUnit(999_999_999_999L),
            currencySymbol = "đ",
            symbolPosition = "after",
            thousandSeparator = "dot",
        )
        private val LONG_FOREIGN_USD = MoneyFormatter.formatCustom(
            money = Money(-999_999_999_99L),
            currencySymbol = "$",
            symbolPosition = "before",
            thousandSeparator = "comma",
            decimalDigits = 2,
        )

        private const val TAG_CONTAINER = "adaptive_matrix_container"
        private const val TAG_SCROLL_CONTENT = "adaptive_scroll_content"
        private const val TAG_AMOUNT_PRIMARY = "adaptive_amount_primary"
        private const val TAG_AMOUNT_SECONDARY = "adaptive_amount_secondary"
        private const val TAG_AMOUNT_HERO = "adaptive_amount_hero"
        private const val TAG_ACTION_CARD = "adaptive_action_card"
        private const val TAG_ERROR_BANNER = "adaptive_error_banner"
        private const val TAG_OFFLINE_BANNER = "adaptive_offline_banner"
        private const val TAG_EMPTY_STATE = "adaptive_empty_state"
        private const val TAG_LOADING_CARD = "adaptive_loading_card"
        private const val TAG_BOTTOM_ACTION_BAR = "adaptive_bottom_action_bar"
        private const val TAG_RAIL_CONTAINER = "adaptive_rail_container"
        private const val TAG_TWO_PANE = "adaptive_two_pane"
        private const val TAG_LEFT_PANE = "adaptive_left_pane"
        private const val TAG_RIGHT_PANE = "adaptive_right_pane"
    }
}
