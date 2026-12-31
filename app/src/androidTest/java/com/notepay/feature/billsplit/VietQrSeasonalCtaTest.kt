package com.notepay.feature.billsplit

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.notepay.R
import com.notepay.core.designsystem.component.button.SEASONAL_OVERLAY_TAG
import com.notepay.core.designsystem.theme.NotePayTheme
import com.notepay.core.designsystem.theme.SeasonalEvent
import com.notepay.core.designsystem.theme.resolveAccent
import com.notepay.core.platform.LocaleHelper
import com.notepay.data.datastore.AppSettingsDataStore
import com.notepay.domain.model.VietQrBank
import com.notepay.domain.model.Wallet
import com.notepay.domain.money.Money
import com.notepay.feature.billsplit.main.sheet.VIETQR_ACCOUNT_NUMBER_TAG
import com.notepay.feature.billsplit.main.sheet.VietQrConfigFullScreenDialog
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VietQrSeasonalCtaTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val context
        get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var file: File
    private lateinit var storeJob: kotlinx.coroutines.Job
    private lateinit var settings: AppSettingsDataStore

    @Before
    fun setup() {
        file = File(context.cacheDir, "seasonal-${UUID.randomUUID()}.preferences_pb")
        storeJob = SupervisorJob()
        settings = AppSettingsDataStore(
            PreferenceDataStoreFactory.create(
                scope = CoroutineScope(storeJob + Dispatchers.IO),
                produceFile = { file },
            ),
        )
    }

    @After
    fun cleanup() {
        runBlocking { storeJob.cancelAndJoin() }
        file.delete()
    }

    @Test
    fun englishDarkLargeFontVietQrSaveTracksPersistedToggleAndOnlySubmitsOnce() {
        val date = mutableStateOf(LocalDate(2026, 12, 20))
        val submitted = mutableListOf<List<String>>()
        showVietQr("en", true, 2f, date) { bin, number, name ->
            submitted += listOf(bin, number, name)
        }

        val save = composeRule.onNodeWithText(label("en", R.string.action_save))
        save.assertIsEnabled().assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithTag(SEASONAL_OVERLAY_TAG, useUnmergedTree = true).assertExists()

        setEnabled(false)
        composeRule.onNodeWithTag(SEASONAL_OVERLAY_TAG, useUnmergedTree = true).assertDoesNotExist()
        setEnabled(true)
        composeRule.onNodeWithTag(SEASONAL_OVERLAY_TAG, useUnmergedTree = true).assertExists()

        save.performClick()
        save.assertIsNotEnabled().performTouchInput { click() }
        composeRule.onNodeWithTag(SEASONAL_OVERLAY_TAG, useUnmergedTree = true).assertDoesNotExist()
        composeRule.runOnIdle {
            assertEquals(listOf(listOf("970000", "123456789", "TEST USER")), submitted)
        }
    }

    @Test
    fun vietnameseLightVietQrShowsNoOverlayOnOrdinaryDayOrWhenInvalid() {
        val date = mutableStateOf(LocalDate(2026, 12, 19))
        showVietQr("vi", false, 1f, date) { _, _, _ -> error("Unexpected submit") }

        composeRule.onNodeWithText(label("vi", R.string.billsplit_receiving_info)).assertExists()
        val save = composeRule.onNodeWithText(label("vi", R.string.action_save))
        save.assertIsEnabled()
        composeRule.onNodeWithTag(SEASONAL_OVERLAY_TAG, useUnmergedTree = true).assertDoesNotExist()

        composeRule.runOnIdle { date.value = LocalDate(2026, 12, 20) }
        composeRule.onNodeWithTag(SEASONAL_OVERLAY_TAG, useUnmergedTree = true).assertExists()

        val account = composeRule.onNodeWithTag(VIETQR_ACCOUNT_NUMBER_TAG)
        account.assertTextContains("123456789").performTextClearance()
        save.assertIsNotEnabled()
        composeRule.onNodeWithTag(SEASONAL_OVERLAY_TAG, useUnmergedTree = true).assertDoesNotExist()
        account.performTextInput("123456789")
        account.assertTextContains("123456789")
        save.assertIsEnabled()
        composeRule.onNodeWithTag(SEASONAL_OVERLAY_TAG, useUnmergedTree = true).assertExists()
    }

    private fun setEnabled(enabled: Boolean) {
        runBlocking { settings.setSeasonalThemesEnabled(enabled) }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            val count = composeRule.onAllNodes(
                androidx.compose.ui.test.hasTestTag(SEASONAL_OVERLAY_TAG),
                useUnmergedTree = true,
            ).fetchSemanticsNodes().size
            count == if (enabled) 1 else 0
        }
    }

    private fun label(locale: String, id: Int): String = LocaleHelper.localizedContext(context, locale).getString(id)

    private fun showVietQr(
        locale: String,
        dark: Boolean,
        fontScale: Float,
        date: androidx.compose.runtime.State<LocalDate>,
        onSave: (String, String, String) -> Unit,
    ) {
        val bank = VietQrBank(1, "970000", "TEST", "Test Bank", "Test Bank", "", true)
        val wallet = Wallet(
            id = 1L,
            name = "Demo",
            initialBalance = Money.ZERO,
            iconKey = Wallet.ICON_BANK,
            colorKey = Wallet.COLOR_PRIMARY,
            bankBin = bank.bin,
            accountNumber = "123456789",
            accountName = "TEST USER",
        )
        composeRule.setContent {
            val enabled by settings.seasonalThemesEnabled.collectAsStateWithLifecycle(initialValue = true)
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, fontScale)) {
                NotePayTheme(
                    darkTheme = dark,
                    appLanguage = locale,
                    reduceMotion = true,
                    seasonalAccent = SeasonalEvent.on(date.value).resolveAccent(enabled),
                ) {
                    VietQrConfigFullScreenDialog(wallet, listOf(bank), onDismiss = {}, onSave = onSave)
                }
            }
        }
    }
}
