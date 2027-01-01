package com.notepay.journey

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import android.view.KeyEvent
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.annotation.StringRes
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.pressBack
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.firebase.FirebaseApp
import com.notepay.BuildConfig
import com.notepay.MainActivity
import com.notepay.R
import com.notepay.core.designsystem.formatter.MoneyFormatter
import com.notepay.core.designsystem.util.localizedName
import com.notepay.core.platform.LocaleHelper
import com.notepay.data.datastore.AppSettingsDataStore
import com.notepay.data.local.NotePayDatabase
import com.notepay.domain.model.Category
import com.notepay.domain.model.Wallet
import com.notepay.domain.money.Money
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

/**
 * Opt-in acceptance on a NEW, disconnected API 34 emulator only.
 *
 * The target uses the ordinary Full/Play DEBUG package and production code, compiled
 * with explicit blank cloud/auth properties for the isolated lab. It is not the
 * ordinary CI APK byte-for-byte and does not substitute Activity, ViewModel,
 * repository or database. No seed writes to financial tables, no account,
 * no clearing an existing database, no fake save callback. All ledger writes are
 * through the visible production controls. Reads use a fresh read-only SQLite
 * connection to the actual Room file, including after closing the Activity.
 *
 * Run explicitly with notepayJourney=fresh-offline-api34, journeyTheme=light|dark,
 * journeyFontScale=1.3|2.0 and journeyAnimationScale=0|1. The host must configure
 * those system values, disable network BEFORE launch/install, exclude cloud
 * credentials/Firebase config and provision a new emulator for each run.
 * The lab source set is absent from the standard instrumentation APK. Explicitly
 * activate notepay.qa.productionJourney and select exactly one method per run.
 * A missing or invalid instrumentation argument fails rather than skipping.
 *
 * Activity relaunch is not process death; no physical TalkBack/multi-window or
 * timing/performance claim follows from this test.
 */
@RunWith(AndroidJUnit4::class)
class ProductionLedgerJourneyTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val arguments get() = InstrumentationRegistry.getArguments()
    private val english get() = LocaleHelper.localizedContext(context, LocaleHelper.LANG_EN)
    private val databaseFile get() = context.getDatabasePath(NotePayDatabase.DB_NAME)

    @Test
    fun homeSaveStatsSettingsBillSplitDebtorAndReopen() {
        require(arguments.getString("notepayJourney") == "fresh-offline-api34") {
            "Dedicated fresh offline emulator acceptance only"
        }
        val theme = requireNotNull(arguments.getString("journeyTheme"))
        require(theme == "light" || theme == "dark")
        val font = requireNotNull(arguments.getString("journeyFontScale")).toFloat()
        require(font == 1.3f || font == 2f)
        val animator = requireNotNull(arguments.getString("journeyAnimationScale")).toFloat()
        require(animator == 0f || animator == 1f)
        requireSafeTarget(animator)

        // A background startup worker may have opened Room. Accept only pristine
        // metadata plus the exact default local wallet, never reset existing data.
        if (databaseFile.exists()) verifyPristineLedger()
        val settings = prepareFreshSettings(theme)

        lateinit var originalExpense: LedgerRow
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertTrue(
                    "Expected real system font scale $font, got ${activity.resources.configuration.fontScale}",
                    abs(activity.resources.configuration.fontScale - font) < 0.01f,
                )
            }
            awaitDisplayed(clickDescription(R.string.nav_home))
            compose.waitUntil(TIMEOUT) {
                databaseFile.isFile && runCatching {
                    readLedger { database -> rowCount(database, "wallets") == 1L }
                }.getOrDefault(false)
            }
            verifyPristineLedger()
            createExpense()
            awaitDisplayed(hasText(label(R.string.action_view_transaction)) and hasClickAction())
            originalExpense = assertSingleExpense()
            // Return to Home occurred through the production onSaved callback.
            awaitDisplayed(clickDescription(R.string.nav_home))
            openStatsAndAssertExpense()
            checkAppearanceSettings(theme, settings)
            openBillSplitAndCreate()
            assertSplits(originalExpense.id, alicePaid = false)
            settleFirstDebtor(scenario)
            assertSplits(originalExpense.id, alicePaid = true)
            assertEquals(originalExpense, assertSingleExpense())
        }

        // Open the SQLite file via an independent read-only connection, then
        // launch MainActivity anew. This proves Activity-reopen durability, not
        // process restart or a destructive migration on user data.
        assertEquals(originalExpense, assertSingleExpense())
        assertSplits(originalExpense.id, alicePaid = true)
        ActivityScenario.launch(MainActivity::class.java).use {
            awaitDisplayed(clickDescription(R.string.nav_home))
            openStatsAndAssertExpense()
            click(clickDescription(R.string.nav_home))
            openBillSplit()
            scrollAndClick(hasText(BOB) and hasClickAction())
            awaitDisplayed(hasText(english.getString(R.string.debtor_detail_title, BOB)))
            scrollTo(hasText(NOTE)).assertIsDisplayed()
            assertEquals(originalExpense, assertSingleExpense())
            assertSplits(originalExpense.id, alicePaid = true)
        }
    }

    private fun prepareFreshSettings(theme: String): AppSettingsDataStore {
        val settings = AppSettingsDataStore(context)
        runBlocking {
            withTimeout(TIMEOUT) {
                assertFalse("Must start with an untouched welcome preference", settings.hasSeenWelcome.first())
                settings.setHasSeenWelcome(true)
                settings.setAppLanguage(LocaleHelper.LANG_EN)
                withContext(Dispatchers.Main) { LocaleHelper.applyLocaleAsync(context, LocaleHelper.LANG_EN) }
                settings.setThemeMode(theme)
                settings.setCurrencyCode("VND")
                settings.setCurrencySymbolPosition("after")
                settings.setCurrencyThousandSeparator("dot")
                settings.setHomeBalanceHidden(false)
                settings.setHomeSmartTipsDismissed(true)
                settings.setLiquidGlassEnabled(false)
                settings.setHapticFeedbackEnabled(false)
                settings.setDailyReminderEnabled(false)
                settings.setBudgetAlertsEnabled(false)
                settings.setWeeklyDigestEnabled(false)
                settings.setSeasonalThemesEnabled(false)
            }
        }
        return settings
    }

    private fun requireSafeTarget(animator: Float) {
        assertTrue("Only debug APKs may run this acceptance", BuildConfig.DEBUG)
        assertTrue(
            "Only the isolated Full/Play .debug target packages",
            context.packageName in setOf("com.notepay.full.debug", "com.notepay.debug"),
        )
        assertTrue(
            "Only an API 34 emulator, not a physical/user phone",
            Build.VERSION.SDK_INT == 34 &&
                Build.HARDWARE in setOf("ranchu", "goldfish") &&
                Build.PRODUCT.startsWith("sdk_gphone"),
        )
        assertTrue("Isolated lab requires blank Supabase URL", BuildConfig.SUPABASE_URL.isBlank())
        assertTrue("Isolated lab requires blank Supabase anonymous key", BuildConfig.SUPABASE_ANON_KEY.isBlank())
        assertTrue("Isolated lab requires blank Google OAuth client ID", BuildConfig.WEB_CLIENT_ID.isBlank())
        assertFalse("Isolated lab must not allow cloud receipt fallback", BuildConfig.ALLOW_SMART_RECEIPT_FALLBACK)
        assertTrue("Isolated lab requires no initialized Firebase app", FirebaseApp.getApps(context).isEmpty())
        assertEquals(
            "Cannot confirm offline state without network-state permission",
            PackageManager.PERMISSION_GRANTED,
            context.checkSelfPermission(Manifest.permission.ACCESS_NETWORK_STATE),
        )
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        assertTrue("Target must have no active network", connectivity.activeNetwork == null)
        @Suppress("DEPRECATION")
        val internet = connectivity.allNetworks.any {
            connectivity.getNetworkCapabilities(it)
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        }
        assertFalse("No Internet-capable network may exist", internet)
        assertEquals(
            "Animator setting must be changed by the dedicated emulator host before launch",
            animator,
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                -1f,
            ),
            0.01f,
        )
    }

    private fun createExpense() {
        click(clickDescription(R.string.quick_add_open_menu))
        scrollAndClick(clickText(R.string.quick_add_expense_title))
        awaitDisplayed(hasText(label(R.string.add_transaction_step_category_title)))
        click(hasContentDescription(Category.FOOD.localizedName(english)) and hasClickAction())
        awaitDisplayed(hasText(label(R.string.add_transaction_step_details_title)))
        for (digit in listOf("9", "0", "0", "0", "0")) {
            click(hasContentDescription(digit) and hasClickAction())
        }
        val note = scrollTo(hasText(label(R.string.transaction_field_note_placeholder)) and hasSetTextAction())
        note.performTextInput(NOTE)
        compose.onNode(hasText(NOTE) and hasSetTextAction()).performImeAction()
        click(clickText(R.string.action_add_transaction))
    }

    private fun openStatsAndAssertExpense() {
        click(clickDescription(R.string.nav_report))
        awaitDisplayed(hasText(label(R.string.stats_screen_title)))
        // Both label and exact independently specified VND amount must occur on
        // the same merged Stats hero semantics node, not another wallet/row.
        val total = hasText(label(R.string.stats_total_expense)) and hasText(EXPENSE_VND)
        awaitDisplayed(hasText(label(R.string.stats_range_month)))
        scrollTo(total).assertIsDisplayed()
    }

    private fun checkAppearanceSettings(theme: String, settings: AppSettingsDataStore) {
        click(clickDescription(R.string.nav_more))
        scrollAndClick(clickText(R.string.utilities_appearance_language_title))
        awaitDisplayed(hasText(label(R.string.utilities_appearance_language_title)))
        val themeLabel = if (theme == "light") R.string.theme_light else R.string.theme_dark
        awaitDisplayed(clickText(themeLabel)).assertIsSelected()
        val seasonal = scrollTo(clickText(R.string.appearance_seasonal_themes_title))
        seasonal.assertIsOff().performTouchInput { click() }
        seasonal.assertIsOn()
        runBlocking { withTimeout(TIMEOUT) { assertTrue(settings.seasonalThemesEnabled.first()) } }
        seasonal.performTouchInput { click() }
        seasonal.assertIsOff()
        runBlocking { withTimeout(TIMEOUT) { assertFalse(settings.seasonalThemesEnabled.first()) } }
        pressBack()
        awaitDisplayed(clickDescription(R.string.nav_home))
        click(clickDescription(R.string.nav_home))
    }

    private fun openBillSplit() {
        click(clickDescription(R.string.quick_add_open_menu))
        scrollAndClick(clickText(R.string.bill_split_title))
        awaitDisplayed(hasText(label(R.string.bill_split_title)))
    }

    private fun actualImeShown(): Boolean = compose.runOnIdle {
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) { "Actual IME insets require API 30+" }
        // This API34 guest has a real Compose Dialog. The IME may own window
        // focus while the Dialog still owns its focused text field. Inspect
        // the actual attached visible application Dialog root, not Espresso's
        // root picker, and never focus a View or query a system dump.
        val dialogs = WindowInspector.getGlobalWindowViews().filter { view ->
            view.isAttachedToWindow && view.isShown && view.hasFocus() &&
                (view.layoutParams as? WindowManager.LayoutParams)?.type == WindowManager.LayoutParams.TYPE_APPLICATION
        }
        check(dialogs.size == 1) { "Expected one visible focused application Dialog root, got ${dialogs.size}" }
        val insets = checkNotNull(dialogs.single().rootWindowInsets) { "Actual Dialog insets unavailable" }
        insets.isVisible(WindowInsets.Type.ime())
    }

    private fun dismissBillSplitKeyboard(vararg participantNames: String) {
        // Adding a participant intentionally leaves the IME available for the
        // next name. The IME can own window focus, so Espresso root selection
        // is not a reliable keyboard-dismiss action on this dialog.
        if (actualImeShown()) {
            keyboardPress(KeyEvent.KEYCODE_BACK)
            compose.waitUntil(TIMEOUT) { !actualImeShown() }
        }
        assertFalse("Actual keyboard is hidden before split controls", actualImeShown())
        awaitDisplayed(isDialog()).assertIsDisplayed()
        scrollInCreateDialog(hasText(label(R.string.billsplit_add_participant))).assertIsDisplayed()
        for (name in participantNames) {
            scrollInCreateDialog(hasText(name) and !hasClickAction()).assertIsDisplayed()
        }
    }

    private fun openBillSplitAndCreate() {
        openBillSplit()
        scrollAndClick(clickText(R.string.billsplit_create_cta))
        awaitDisplayed(isDialog()).assertIsDisplayed()
        scrollAndClickInCreateDialog(hasText(NOTE, substring = true) and hasClickAction())
        clickInCreateDialog(clickText(R.string.billsplit_continue))
        awaitDisplayed(hasText(label(R.string.billsplit_add_participant)) and insideCreateDialog)
        for (name in listOf(ALICE, BOB)) {
            scrollInCreateDialog(hasText(label(R.string.billsplit_person_name)) and hasSetTextAction())
                .performTextInput(name)
            scrollAndClickInCreateDialog(clickDescription(R.string.billsplit_add_person))
        }
        dismissBillSplitKeyboard(ALICE, BOB)
        scrollAndClickInCreateDialog(clickText(R.string.billsplit_split_include_me))
        clickInCreateDialog(clickText(R.string.billsplit_save_invoice_split))
        // Feedback from the actual ViewModel after repository completion.
        val message = hasText(label(R.string.feedback_bill_split_created))
        awaitDisplayed(message)
        assertEquals(1, count(message))
    }

    private fun settleFirstDebtor(scenario: ActivityScenario<MainActivity>) {
        scrollAndClick(hasText(ALICE) and hasClickAction())
        awaitDisplayed(hasText(english.getString(R.string.debtor_detail_title, ALICE)))
        scrollTo(hasText(NOTE)).assertIsDisplayed()
        click(clickText(R.string.action_confirm_payment))
        scrollAndClick(clickText(R.string.billsplit_record_cash_payment))

        val success = hasText(label(R.string.feedback_bill_split_marked_paid))
        awaitDisplayed(success)
        assertEquals("Exactly one displayed settlement feedback", 1, count(success))
        awaitDisplayed(hasText(label(R.string.bill_split_title)))
        // Observe natural dismissal, then lifecycle STOP/START without firing
        // another action. No artificial sleep or manual callback invocation.
        compose.waitUntil(TIMEOUT) { count(success) == 0 }
        scenario.moveToState(Lifecycle.State.CREATED)
        scenario.moveToState(Lifecycle.State.RESUMED)
        awaitDisplayed(hasText(label(R.string.bill_split_title)))
        scrollTo(hasText(BOB) and hasClickAction()).assertIsDisplayed()
        compose.waitForIdle()
        assertEquals("No replayed settlement feedback on resume", 0, count(success))
    }

    private fun label(@StringRes id: Int): String = english.getString(id)
    private fun clickText(@StringRes id: Int) = hasText(label(id)) and hasClickAction()
    private fun clickDescription(@StringRes id: Int) = hasContentDescription(label(id)) and hasClickAction()

    private fun count(matcher: SemanticsMatcher) = compose.onAllNodes(matcher).fetchSemanticsNodes().size

    private fun displayedIndices(matcher: SemanticsMatcher): List<Int> {
        val collection = compose.onAllNodes(matcher)
        return collection.fetchSemanticsNodes().indices.filter { collection[it].isDisplayed() }
    }

    private fun awaitDisplayed(
        matcher: SemanticsMatcher,
        onWaiting: (() -> Unit)? = null,
    ): SemanticsNodeInteraction {
        compose.waitUntil(TIMEOUT) {
            val displayed = displayedIndices(matcher).size == 1
            if (!displayed) onWaiting?.invoke()
            displayed
        }
        return compose.onAllNodes(matcher)[displayedIndices(matcher).single()].assertIsDisplayed()
    }

    private fun click(matcher: SemanticsMatcher) {
        awaitDisplayed(matcher).assertIsEnabled().performTouchInput { click() }
    }

    private fun scrollAndClick(matcher: SemanticsMatcher) {
        scrollTo(matcher).assertIsEnabled().performTouchInput { click() }
    }

    // BillSplitCreateSheet is a separate full-screen Dialog with its own
    // LazyColumn. The activity's underlying scrollable still has semantics;
    // never scroll it when an uncomposed participant belongs to the Dialog.
    private val insideCreateDialog = hasAnyAncestor(isDialog())

    private fun scrollInCreateDialog(matcher: SemanticsMatcher) =
        scrollTo(matcher and insideCreateDialog, hasScrollAction() and insideCreateDialog)

    private fun scrollAndClickInCreateDialog(matcher: SemanticsMatcher) {
        scrollInCreateDialog(matcher).assertIsEnabled().performTouchInput { click() }
    }

    private fun clickInCreateDialog(matcher: SemanticsMatcher) {
        click(matcher and insideCreateDialog)
    }

    private fun scrollTo(
        matcher: SemanticsMatcher,
        scrolling: SemanticsMatcher = hasScrollAction(),
    ): SemanticsNodeInteraction {
        if (displayedIndices(matcher).size == 1) return awaitDisplayed(matcher)
        if (count(matcher) == 1) {
            compose.onNode(matcher).performScrollTo()
        } else {
            // Lazy item not yet composed. Refuse ambiguous scroll containers
            // rather than clicking an off-screen or different route's control.
            val candidates = displayedIndices(scrolling)
            check(candidates.size == 1) { "Expected a unique visible scroll container; got ${candidates.size}" }
            compose.onAllNodes(scrolling)[candidates.single()].performScrollToNode(matcher)
        }
        return awaitDisplayed(matcher)
    }

    private fun <T> readLedger(block: (SQLiteDatabase) -> T): T {
        assertTrue("Actual Room file must exist", databaseFile.isFile)
        return SQLiteDatabase.openDatabase(
            databaseFile.absolutePath,
            null,
            SQLiteDatabase.OPEN_READONLY,
        ).use(block)
    }

    private fun rowCount(database: SQLiteDatabase, table: String): Long =
        database.rawQuery("SELECT COUNT(*) FROM " + '"' + table.replace("\"", "\"\"") + '"', null)
            .use { cursor ->
                check(cursor.moveToFirst())
                cursor.getLong(0)
            }

    private fun verifyPristineLedger() {
        readLedger { database ->
            val tables = database.rawQuery(
                "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'",
                null,
            ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
            val metadata = setOf("room_master_table", "android_metadata", "wallets")
            tables.filterNot(metadata::contains).forEach { table ->
                assertEquals("No pre-existing app rows in $table", 0L, rowCount(database, table))
            }
            assertEquals("Only the actual app's untouched default wallet", 1L, rowCount(database, "wallets"))
            database.rawQuery(
                """SELECT COUNT(*) FROM wallets WHERE name = ? AND initial_balance_cents = 0
                    AND is_active = 1 AND is_archived = 0 AND is_shared = 0 AND remote_id IS NULL
                    AND bank_bin IS NULL AND account_number IS NULL AND account_name IS NULL
                    AND linked_package_name IS NULL AND budget_limit_cents IS NULL""".trimIndent(),
                arrayOf(Wallet.default().name),
            ).use { cursor ->
                check(cursor.moveToFirst())
                assertEquals("Default wallet is pristine and local", 1L, cursor.getLong(0))
            }
        }
    }

    private data class LedgerRow(val id: Long, val wallet: Long, val cents: Long)

    private fun assertSingleExpense(): LedgerRow = readLedger { database ->
        assertEquals("No duplicate or fabricated income rows", 1L, rowCount(database, "transactions"))
        database.rawQuery(
            """SELECT id, wallet_id, amount_cents, type, note, sync_status, is_internal_transfer,
                deleted_at_epoch_ms FROM transactions""".trimIndent(),
            null,
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(EXPENSE_CENTS, cursor.getLong(2))
            assertEquals("EXPENSE", cursor.getString(3))
            assertEquals(NOTE, cursor.getString(4))
            assertEquals("LOCAL_ONLY", cursor.getString(5))
            assertEquals(0, cursor.getInt(6))
            assertTrue(cursor.isNull(7))
            val row = LedgerRow(cursor.getLong(0), cursor.getLong(1), cursor.getLong(2))
            assertFalse(cursor.moveToNext())
            row
        }
    }

    private fun assertSplits(parent: Long, alicePaid: Boolean) {
        readLedger { database ->
            assertEquals("Exactly two persisted split rows", 2L, rowCount(database, "bill_splits"))
            database.rawQuery(
                "SELECT transaction_id, debtor_name, amount_cents, is_paid, paid_at FROM bill_splits ORDER BY debtor_name",
                null,
            ).use { cursor ->
                for ((name, paid) in listOf(ALICE to alicePaid, BOB to false)) {
                    assertTrue(cursor.moveToNext())
                    assertEquals(parent, cursor.getLong(0))
                    assertEquals(name, cursor.getString(1))
                    assertEquals(SPLIT_CENTS, cursor.getLong(2))
                    assertEquals(if (paid) 1 else 0, cursor.getInt(3))
                    assertEquals(!paid, cursor.isNull(4))
                }
                assertFalse(cursor.moveToNext())
            }
            database.rawQuery("PRAGMA foreign_key_check", null).use { cursor ->
                assertFalse("No orphan split rows", cursor.moveToFirst())
            }
        }
    }

    private data class HistoryRow(
        val id: Long,
        val parentId: Long,
        val note: String,
        val cents: Long,
        val paid: Boolean,
        val paidAt: Long?,
        val reconciliationId: Long?,
    )

    private fun historyRows(): List<HistoryRow> = readLedger { db ->
        db.rawQuery(
            """SELECT s.id, s.transaction_id, t.note, s.amount_cents, s.is_paid,
                s.paid_at, s.reconciliation_tx_id
                FROM bill_splits s JOIN transactions t ON t.id = s.transaction_id
                WHERE s.debtor_name = ? ORDER BY s.created_at DESC, s.id DESC""".trimIndent(),
            arrayOf("QA Debtor"),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(
                    HistoryRow(
                        cursor.getLong(0), cursor.getLong(1), cursor.getString(2),
                        cursor.getLong(3), cursor.getInt(4) == 1,
                        if (cursor.isNull(5)) null else cursor.getLong(5),
                        if (cursor.isNull(6)) null else cursor.getLong(6),
                    ),
                )
            }
        }
    }

    private fun readTable(table: String): List<List<String?>> = readLedger { db ->
        require(table in setOf("transactions", "wallets", "bill_split_create_receipts"))
        val order = if (table == "bill_split_create_receipts") "request_id" else "id"
        db.rawQuery("SELECT * FROM $table ORDER BY $order", null).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(
                    List(cursor.columnCount) { i -> if (cursor.isNull(i)) null else cursor.getString(i) },
                )
            }
        }
    }

    private fun transactionId(note: String, vnd: Long, type: String): Long = readLedger { db ->
        db.rawQuery(
            """SELECT id FROM transactions WHERE note = ? AND amount_cents = ? AND type = ?
                AND sync_status = 'LOCAL_ONLY' AND deleted_at_epoch_ms IS NULL
                AND is_internal_transfer = 0""".trimIndent(),
            arrayOf(note, (vnd * 100).toString(), type),
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            val id = cursor.getLong(0)
            assertFalse(cursor.moveToNext())
            id
        }
    }

    private data class SaveLedgerEvidence(
        val totalRows: Long,
        val expectedNoteRows: Long,
        val rows: List<String>,
    )

    private fun saveLedgerEvidence(expectedNote: String): SaveLedgerEvidence = readLedger { db ->
        val total = rowCount(db, "transactions")
        val matching = db.rawQuery("SELECT COUNT(*) FROM transactions WHERE note = ?", arrayOf(expectedNote))
            .use { cursor ->
                check(cursor.moveToFirst())
                cursor.getLong(0)
            }
        val knownNotes = setOf("QA Link", "QA Receipt", "QA Second", "QA First", NOTE)
        val knownCategories = setOf(Category.FOOD.id, Category.SALARY.id)
        val rows = db.rawQuery(
            """SELECT id, note, amount_cents, type, wallet_id, category, sync_status,
                deleted_at_epoch_ms FROM transactions ORDER BY id LIMIT 12""".trimIndent(),
            null,
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val note = cursor.getString(1).takeIf { it in knownNotes } ?: "<redacted>"
                    val type = cursor.getString(3).takeIf { it in setOf("INCOME", "EXPENSE") } ?: "<unknown>"
                    val category = cursor.getString(5).takeIf { it in knownCategories } ?: "<other>"
                    val sync = cursor.getString(6).takeIf { it in setOf("LOCAL_ONLY", "PENDING", "SYNCED", "FAILED") }
                        ?: "<unknown>"
                    add(
                        "id=${cursor.getLong(0)},note=$note,cents=${cursor.getLong(2)},type=$type," +
                            "wallet=${cursor.getLong(4)},category=$category,sync=$sync,deleted=${!cursor.isNull(7)}",
                    )
                }
            }
        }
        SaveLedgerEvidence(total, matching, rows)
    }

    private fun saveUiEvidence(note: String): String {
        // Fresh offline lab only; report counts for explicitly known labels,
        // never dump arbitrary free text, credentials, or a whole semantics tree.
        val matchers = listOf(
            "home" to clickDescription(R.string.nav_home),
            "categoryStep" to hasText(label(R.string.add_transaction_step_category_title)),
            "detailsStep" to hasText(label(R.string.add_transaction_step_details_title)),
            "saveAction" to clickText(R.string.action_add_transaction),
            "numericKeypadVisible" to (hasContentDescription("1") and hasClickAction()),
            "viewAction" to clickText(R.string.action_view_transaction),
            "viewLabel" to hasText(label(R.string.action_view_transaction)),
            "createdFeedback" to hasText(label(R.string.feedback_transaction_created)),
            "saveFailed" to hasText(label(R.string.feedback_transaction_save_failed)),
            "retry" to clickText(R.string.action_retry),
            "categoryInvalid" to hasText(label(R.string.transaction_validation_category)),
            "amountInvalid" to hasText(label(R.string.transaction_validation_amount)),
            "walletInvalid" to hasText(label(R.string.transaction_validation_wallet)),
            "amountWalletInvalid" to hasText(label(R.string.transaction_validation_amount_wallet)),
            "formInvalid" to hasText(label(R.string.transaction_validation_form)),
            "sharedWriteDenied" to hasText(label(R.string.shared_wallet_viewer_cannot_write)),
            "expectedNoteField" to (hasText(note) and hasSetTextAction()),
        )
        return matchers.joinToString(",") { (name, matcher) ->
            "$name=${runCatching { displayedIndices(matcher).size }.getOrDefault(-1)}"
        }
    }

    private fun observedSaveFeedback(): Set<String> {
        val labels = linkedMapOf(
            "created" to R.string.feedback_transaction_created,
            "saveFailed" to R.string.feedback_transaction_save_failed,
            "categoryInvalid" to R.string.transaction_validation_category,
            "amountInvalid" to R.string.transaction_validation_amount,
            "walletInvalid" to R.string.transaction_validation_wallet,
            "amountWalletInvalid" to R.string.transaction_validation_amount_wallet,
            "formInvalid" to R.string.transaction_validation_form,
            "sharedWriteDenied" to R.string.shared_wallet_viewer_cannot_write,
        )
        val matchers = labels.mapValues { (_, id) -> hasText(label(id)) }
        val collection = compose.onAllNodes(matchers.values.reduce { first, second -> first or second })
        val nodes = collection.fetchSemanticsNodes()
        return buildSet {
            for ((index, node) in nodes.withIndex()) {
                if (collection[index].isDisplayed()) {
                    addAll(matchers.filterValues { it.matches(node) }.keys)
                }
            }
        }
    }

    private val transactionSaveButton: SemanticsMatcher
        get() = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button) and
            clickText(R.string.action_add_transaction)

    private fun enterTransactionNote(note: String) {
        scrollTo(hasText(label(R.string.transaction_field_note_placeholder)) and hasSetTextAction())
            .performTextInput(note)
        compose.onNode(hasText(note) and hasSetTextAction()).performImeAction()
    }

    private fun verifyEmptyAmountRejected(note: String) {
        // Real fresh form, valid selected category and actual wallet. No test-side
        // dismissal or waiting for the prior split snackbar to expire.
        awaitDisplayed(hasContentDescription("1") and hasClickAction())
        scrollTo(hasText(Wallet.default().name) and hasClickAction())
        compose.waitForIdle()
        val before = saveLedgerEvidence(note)
        assertEquals(0L, before.expectedNoteRows)
        awaitDisplayed(transactionSaveButton).assertIsEnabled().performTouchInput { click() }

        val validation = hasText(label(R.string.transaction_validation_amount))
        awaitDisplayed(validation)
        val save = awaitDisplayed(transactionSaveButton).assertIsEnabled().fetchSemanticsNode().boundsInRoot
        val surface = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite) and
            (validation or hasAnyDescendant(validation))
        val nodes = compose.onAllNodes(surface, useUnmergedTree = true)
        val feedbackBounds = nodes.fetchSemanticsNodes().mapIndexedNotNull { index, node ->
            node.boundsInRoot.takeIf { nodes[index].isDisplayed() }
        }
        assertTrue("Actual inline validation feedback surface is visible", feedbackBounds.isNotEmpty())
        assertTrue(
            "Current form rejection must not overlap Save: $feedbackBounds vs $save",
            feedbackBounds.none { it.overlaps(save) },
        )
        assertEquals("Invalid save must not change ledger", before, saveLedgerEvidence(note))
    }

    private fun createLedgerTransaction(note: String, vnd: Long, income: Boolean) {
        awaitDisplayed(clickDescription(R.string.nav_home))
        click(clickDescription(R.string.quick_add_open_menu))
        scrollAndClick(clickText(R.string.quick_add_expense_title))
        awaitDisplayed(hasText(label(R.string.add_transaction_step_category_title)))
        assertEquals(
            "Prior split feedback must not follow into a new transaction",
            0,
            displayedIndices(hasText(label(R.string.feedback_bill_split_created))).size,
        )
        val type = if (income) R.string.transaction_type_income else R.string.transaction_type_expense
        val category = if (income) Category.SALARY else Category.FOOD
        click(clickText(type))
        click(hasContentDescription(category.localizedName(english)) and hasClickAction())
        awaitDisplayed(hasText(label(R.string.add_transaction_step_details_title)))
        awaitDisplayed(hasContentDescription("${category.localizedName(english)}, ${label(type)}") and hasClickAction())
        if (income) {
            enterTransactionNote(note)
            verifyEmptyAmountRejected(note)
        }
        for (digit in vnd.toString()) click(hasContentDescription(digit.toString()) and hasClickAction())
        if (!income) enterTransactionNote(note)
        val expectedType = if (income) "INCOME" else "EXPENSE"
        val before = saveLedgerEvidence(note)
        assertEquals("Synthetic note must be new before save", 0L, before.expectedNoteRows)
        val observedFeedback = linkedSetOf<String>()
        var nextSampleNanos = 0L
        var saveGeometry = "<save target not captured>"
        var saveStage = "wait for IME closure"
        try {
            // Real note Done clears focus. The keypad is only composed when
            // the IME is hidden; wait for it before targeting the moving Save CTA.
            awaitDisplayed(hasContentDescription("1") and hasClickAction())
            compose.waitForIdle()
            saveStage = "actual pointer tap"
            val saveNode = awaitDisplayed(transactionSaveButton).assertIsEnabled()
            val bounds = saveNode.getUnclippedBoundsInRoot()
            val semantic = saveNode.fetchSemanticsNode()
            saveGeometry = "target=$bounds, visible=${semantic.boundsInRoot}, size=${semantic.size}"
            assertTrue("Save target width: ${bounds.width}", bounds.width >= 48.dp)
            assertTrue("Save target height: ${bounds.height}", bounds.height >= 48.dp)
            assertTrue("Save target clipped horizontally", semantic.boundsInRoot.width >= semantic.size.width - 2f)
            assertTrue("Save target clipped vertically", semantic.boundsInRoot.height >= semantic.size.height - 2f)
            saveNode.performTouchInput { click() }
            saveStage = "await feedback and persisted row"
            awaitDisplayed(hasText(label(R.string.action_view_transaction)) and hasClickAction()) {
                // Sample bounded known feedback without changing the same 15s wait.
                val now = System.nanoTime()
                if (now >= nextSampleNanos) {
                    nextSampleNanos = now + 500_000_000L
                    observedFeedback += runCatching { observedSaveFeedback() }.getOrDefault(emptySet())
                }
            }
            compose.waitUntil(TIMEOUT) {
                runCatching { transactionId(note, vnd, expectedType) }.isSuccess
            }
            assertEquals("Exactly one persisted row for the new synthetic note", 1L, saveLedgerEvidence(note).expectedNoteRows)
            awaitDisplayed(clickDescription(R.string.nav_home))
        } catch (failure: Throwable) {
            val after = runCatching { saveLedgerEvidence(note).toString() }.getOrDefault("<ledger unavailable>")
            val ui = runCatching { saveUiEvidence(note) }.getOrDefault("<semantics unavailable>")
            throw AssertionError(
                "Synthetic save failed: expected note=$note, type=$expectedType, cents=${vnd * 100}; " +
                    "stage=$saveStage; saveGeometry=$saveGeometry; before=$before; after=$after; " +
                    "displayed=$ui; observedFeedback=$observedFeedback",
                failure,
            )
        }
    }

    private fun assertLocalReconciliationFixture(incomeId: Long) {
        val parentId = transactionId("QA Link", 11_000, "EXPENSE")
        val split = historyRows().single()
        assertEquals("QA Link", split.note)
        assertEquals(1_100_000L, split.cents)
        assertFalse(split.paid)
        assertTrue("Synthetic split is not already reconciled", split.reconciliationId == null)
        val walletIds = readLedger { database ->
            listOf(parentId to "EXPENSE", incomeId to "INCOME").map { (id, type) ->
                database.rawQuery(
                    """SELECT t.wallet_id, t.occurred_at FROM transactions t
                        JOIN wallets w ON w.id = t.wallet_id
                        WHERE t.id = ? AND t.type = ? AND t.amount_cents = 1100000
                        AND t.is_internal_transfer = 0 AND t.deleted_at_epoch_ms IS NULL
                        AND t.sync_status = 'LOCAL_ONLY' AND COALESCE(TRIM(t.remote_id), '') = ''
                        AND w.is_shared = 0 AND w.sync_status = 'LOCAL_ONLY'
                        AND COALESCE(TRIM(w.remote_id), '') = '' AND w.name = ?""".trimIndent(),
                    arrayOf(id.toString(), type, Wallet.default().name),
                ).use { cursor ->
                    assertTrue("Exact eligible synthetic $type row in default local wallet", cursor.moveToFirst())
                    val walletId = cursor.getLong(0)
                    assertTrue("Synthetic $type occurredAt is persisted", cursor.getLong(1) > 0L)
                    assertFalse(cursor.moveToNext())
                    walletId
                }
            }
        }
        assertEquals("Both eligible synthetic rows use the same local wallet", 1, walletIds.distinct().size)
    }

    private fun reconciliationUiEvidence(candidate: SemanticsMatcher): String {
        val known = linkedMapOf(
            "transferRadio" to clickText(R.string.billsplit_receive_by_transfer),
            "chooseTitle" to hasText(label(R.string.billsplit_choose_matching_transaction)),
            "noIncome" to hasText(label(R.string.billsplit_no_recent_income)),
            "candidate" to candidate,
            "confirm" to clickText(R.string.billsplit_confirm_reconcile),
            "expandHandle" to SemanticsMatcher.keyIsDefined(SemanticsActions.Expand),
            "collapseHandle" to SemanticsMatcher.keyIsDefined(SemanticsActions.Collapse),
            "scrollContainers" to hasScrollAction(),
        )
        return known.map { (key, matcher) ->
            val nodes = compose.onAllNodes(matcher)
            val evidence = nodes.fetchSemanticsNodes().mapIndexed { index, node ->
                "visible=${nodes[index].isDisplayed()},bounds=${node.boundsInRoot}"
            }
            "$key=$evidence"
        }.joinToString(", ")
    }

    private fun scrollReconciliationTo(
        matcher: SemanticsMatcher,
        sheetScroll: SemanticsMatcher,
    ): SemanticsNodeInteraction {
        val inSheet = matcher and hasAnyAncestor(sheetScroll)
        val gutterPx = with(compose.density) { 8.dp.toPx() }
        for (step in 0..8) {
            val viewportNode = awaitDisplayed(sheetScroll)
            val viewport = viewportNode.getUnclippedBoundsInRoot()
            val visible = displayedIndices(inSheet)
            check(visible.size <= 1) { "Ambiguous reconciliation control" }
            if (visible.size == 1) {
                val target = awaitDisplayed(inSheet)
                val bounds = target.getUnclippedBoundsInRoot()
                val middleY = bounds.top + (bounds.bottom - bounds.top) / 2
                if (middleY > viewport.top && middleY < viewport.bottom) return target
            }
            if (step == 8) break
            val before = viewportNode.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
            // Swipe the outer Column's own 20dp content padding, not the
            // nested income list or another route behind the modal.
            viewportNode.performTouchInput {
                swipe(
                    start = Offset(gutterPx, height * 0.8f),
                    end = Offset(gutterPx, height * 0.2f),
                    durationMillis = 400,
                )
            }
            compose.waitForIdle()
            val after = awaitDisplayed(sheetScroll).fetchSemanticsNode()
                .config[SemanticsProperties.VerticalScrollAxisRange].value()
            assertTrue("Reconciliation sheet did not scroll toward the control: $before to $after", after > before)
        }
        throw AssertionError("Reconciliation control remains outside its visible sheet viewport")
    }

    private fun chooseActualReconciliationCandidate(incomeId: Long) {
        assertLocalReconciliationFixture(incomeId)
        val transfer = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton) and
            clickText(R.string.billsplit_receive_by_transfer)
        val signedReceiptAmount = "+${MoneyFormatter.format(Money(1_100_000L))}"
        val candidate = hasText("QA Receipt") and hasText(signedReceiptAmount) and hasClickAction()
        val expand = SemanticsMatcher.keyIsDefined(SemanticsActions.Expand)
        val collapse = SemanticsMatcher.keyIsDefined(SemanticsActions.Collapse)
        // The outer payment Column contains the transfer radio. Neither the
        // underlying history list nor the nested income LazyColumn does.
        val sheetScroll = hasScrollAction() and hasAnyDescendant(transfer)
        var beforeExpand = "<not captured>"
        var afterExpand = "<not captured>"
        try {
            scrollAndClick(transfer)
            compose.onNode(transfer).assertIsSelected()
            beforeExpand = reconciliationUiEvidence(candidate)
            val visibleExpand = displayedIndices(expand)
            if (visibleExpand.isNotEmpty()) {
                assertEquals("One actual visible Expand sheet handle", 1, visibleExpand.size)
                val handle = awaitDisplayed(expand)
                val bounds = handle.getUnclippedBoundsInRoot()
                // Expand semantics can remain visible when the sheet already
                // occupies most of the window. Drag only if there is actual
                // physical room; otherwise prove contiguous usable height.
                if (bounds.top >= 180.dp) {
                    val dragPx = with(compose.density) { 180.dp.toPx() }
                    handle.performTouchInput {
                        swipe(
                            start = center,
                            end = Offset(center.x, center.y - dragPx),
                            durationMillis = 300,
                        )
                    }
                    compose.waitUntil(TIMEOUT) {
                        displayedIndices(expand).isEmpty() && displayedIndices(collapse).size == 1
                    }
                    val expandedBounds = awaitDisplayed(collapse).getUnclippedBoundsInRoot()
                    assertTrue("Actual sheet handle moved up: $bounds to $expandedBounds", expandedBounds.top < bounds.top)
                } else {
                    val viewport = awaitDisplayed(sheetScroll).getUnclippedBoundsInRoot()
                    assertTrue(
                        "Handle without drag room must have an actual usable sheet viewport: $bounds / $viewport",
                        viewport.top >= bounds.bottom - 2.dp && viewport.top <= bounds.bottom + 8.dp &&
                            viewport.bottom - viewport.top >= 400.dp,
                    )
                }
                compose.onNode(transfer).assertIsSelected()
            }
            afterExpand = reconciliationUiEvidence(candidate)
            val chooseTitle = hasText(label(R.string.billsplit_choose_matching_transaction))
            scrollReconciliationTo(chooseTitle, sheetScroll).assertIsDisplayed()
            scrollReconciliationTo(candidate, sheetScroll).assertIsEnabled().performTouchInput { click() }
            val selected = hasContentDescription(label(R.string.billsplit_selected))
            awaitDisplayed(candidate and (selected or hasAnyDescendant(selected)) and hasAnyAncestor(sheetScroll))
                .assertIsDisplayed()
            val confirm = clickText(R.string.billsplit_confirm_reconcile)
            scrollReconciliationTo(confirm, sheetScroll).assertIsEnabled().performTouchInput { click() }
        } catch (failure: Throwable) {
            throw AssertionError(
                "Eligible synthetic receipt ID=$incomeId; beforeExpand=$beforeExpand; afterExpand=$afterExpand; " +
                    "current=${runCatching { reconciliationUiEvidence(candidate) }.getOrDefault("<unavailable>")}",
                failure,
            )
        }
    }

    private fun tapRouteBack(@StringRes backId: Int, expectedRoute: SemanticsMatcher) {
        val back = clickDescription(backId)
        // The setup route exposes its own production Back button. A closing
        // Dialog must no longer be visible before a real pointer enters it.
        // Do not ask Espresso to select an unfocused platform window.
        compose.waitUntil(TIMEOUT) {
            val visibleApplicationDialogs = compose.runOnIdle {
                WindowInspector.getGlobalWindowViews().count { view ->
                    view.isAttachedToWindow && view.isShown &&
                        (view.layoutParams as? WindowManager.LayoutParams)?.type == WindowManager.LayoutParams.TYPE_APPLICATION
                }
            }
            visibleApplicationDialogs == 0 && displayedIndices(isDialog()).isEmpty() &&
                displayedIndices(back).size == 1
        }
        val target = awaitDisplayed(back).assertIsEnabled()
        val bounds = target.getUnclippedBoundsInRoot()
        val semantic = target.fetchSemanticsNode()
        assertTrue("Back target width: $bounds", bounds.width >= 48.dp)
        assertTrue("Back target height: $bounds", bounds.height >= 48.dp)
        assertTrue("Back target clipped horizontally", semantic.boundsInRoot.width >= semantic.size.width - 2f)
        assertTrue("Back target clipped vertically", semantic.boundsInRoot.height >= semantic.size.height - 2f)
        target.performTouchInput { click() }
        awaitDisplayed(expectedRoute)
    }

    private fun splitOne(note: String) {
        openBillSplit()
        scrollAndClick(clickText(R.string.billsplit_create_cta))
        awaitDisplayed(isDialog()).assertIsDisplayed()
        scrollAndClickInCreateDialog(hasText(note, substring = true) and hasClickAction())
        clickInCreateDialog(clickText(R.string.billsplit_continue))
        awaitDisplayed(hasText(label(R.string.billsplit_add_participant)) and insideCreateDialog)
        scrollInCreateDialog(hasText(label(R.string.billsplit_person_name)) and hasSetTextAction())
            .performTextInput("QA Debtor")
        scrollAndClickInCreateDialog(clickDescription(R.string.billsplit_add_person))
        dismissBillSplitKeyboard("QA Debtor")
        scrollAndClickInCreateDialog(clickText(R.string.billsplit_split_group_only))
        clickInCreateDialog(clickText(R.string.billsplit_save_invoice_split))
        awaitDisplayed(hasText(label(R.string.feedback_bill_split_created)))
        compose.waitUntil(TIMEOUT) { historyRows().count { it.note == note } == 1 }
        awaitDisplayed(hasText(label(R.string.bill_split_title)))
        tapRouteBack(R.string.billsplit_cd_back, clickDescription(R.string.nav_home))
    }

    private val keyboardFocused =
        SemanticsMatcher.expectValue(SemanticsProperties.Focused, true)

    private fun keyboardPress(keyCode: Int) {
        instrumentation.sendKeyDownUpSync(keyCode)
        compose.waitForIdle()
    }

    private fun isKeyboardFocused(matcher: SemanticsMatcher): Boolean =
        count(matcher and keyboardFocused) == 1

    private fun awaitFocus(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        compose.waitUntil(TIMEOUT) { isKeyboardFocused(matcher) }
        return compose.onNode(matcher and keyboardFocused).assertIsFocused()
    }

    private fun tabTo(matcher: SemanticsMatcher, maxTabs: Int, forbidden: SemanticsMatcher? = null) {
        repeat(maxTabs) {
            if (isKeyboardFocused(matcher)) return
            if (forbidden != null) assertFalse("Traversal skipped preceding control", isKeyboardFocused(forbidden))
            keyboardPress(KeyEvent.KEYCODE_TAB)
        }
        awaitFocus(matcher)
    }

    private fun deleteAction(note: String, amount: String): SemanticsMatcher =
        SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button) and
            hasContentDescription(english.getString(R.string.billsplit_history_delete_format, note, amount)) and
            hasClickAction()

    private fun assertFocusedTarget(matcher: SemanticsMatcher) {
        val node = awaitFocus(matcher).assertIsDisplayed().assertIsEnabled()
        val bounds = node.getUnclippedBoundsInRoot()
        assertTrue("Touch target width: ${bounds.width}", bounds.width >= 48.dp)
        assertTrue("Touch target height: ${bounds.height}", bounds.height >= 48.dp)
        val semantic = node.fetchSemanticsNode()
        assertTrue("Action clipped horizontally", semantic.boundsInRoot.width >= semantic.size.width - 2f)
        assertTrue("Action clipped vertically", semantic.boundsInRoot.height >= semantic.size.height - 2f)
        val footer = awaitDisplayed(clickText(R.string.action_confirm_payment)).fetchSemanticsNode()
        assertTrue("Action covered by payment footer", semantic.boundsInRoot.bottom <= footer.boundsInRoot.top + 2f)
    }

    private fun actualUnmergedAction(label: SemanticsMatcher): SemanticsMatcher {
        // A clickable parent may contain a separately clickable QR control.
        // Match the nearest clickable node that owns the label, never the
        // parent card merely because that nested action is its descendant.
        val owner = hasClickAction() and (label or hasAnyDescendant(label))
        return owner and !hasAnyDescendant(owner)
    }

    private fun historyCreateAction(): SemanticsMatcher =
        actualUnmergedAction(hasText(label(R.string.billsplit_create_cta)))

    private fun historyQrAction(): SemanticsMatcher = actualUnmergedAction(
        hasContentDescription(label(R.string.billsplit_setup_vietqr_short)) or
            hasContentDescription(label(R.string.billsplit_share_qr_image)),
    )

    private fun historyActionGeometry(matcher: SemanticsMatcher): String {
        val nodes = compose.onAllNodes(matcher, useUnmergedTree = true)
        return nodes.fetchSemanticsNodes().mapIndexed { index, node ->
            val unclipped = runCatching { nodes[index].getUnclippedBoundsInRoot() }.getOrNull()
            "visible=${nodes[index].isDisplayed()},clipped=${node.boundsInRoot},unclipped=$unclipped"
        }.toString()
    }

    private fun historyRouteEvidence(): String {
        val known = linkedMapOf(
            "billSplitTitle" to hasText(label(R.string.bill_split_title)),
            "debtorTitle" to hasText(english.getString(R.string.debtor_detail_title, "QA Debtor")),
            "debtorCard" to (hasText("QA Debtor") and hasClickAction()),
            "confirmPayment" to clickText(R.string.action_confirm_payment),
            "createFab" to clickText(R.string.billsplit_create_cta),
            "priorTransactionFeedback" to hasText(label(R.string.feedback_transaction_created)),
            "priorSplitFeedback" to hasText(label(R.string.feedback_bill_split_created)),
            "dialog" to isDialog(),
            "createDialogTitle" to (hasText(label(R.string.quick_add_bill_split_title)) and hasAnyAncestor(isDialog())),
            "createDialogChooseTransaction" to (hasText(label(R.string.billsplit_choose_transaction)) and hasAnyAncestor(isDialog())),
            "createDialogParticipants" to (hasText(label(R.string.billsplit_add_participant)) and hasAnyAncestor(isDialog())),
            "qrDialogClose" to (hasContentDescription(label(R.string.billsplit_close_config)) and hasAnyAncestor(isDialog())),
            "qrDialogChooseBank" to (hasText(label(R.string.billsplit_choose_receiving_bank)) and hasAnyAncestor(isDialog())),
            "qrDialogAccount" to (hasText(label(R.string.billsplit_receiving_info)) and hasAnyAncestor(isDialog())),
            "deleteDialog" to (hasText(label(R.string.confirm_delete_bill_title)) and hasAnyAncestor(isDialog())),
            "scrollContainers" to hasScrollAction(),
        )
        return known.map { (name, matcher) ->
            val nodes = compose.onAllNodes(matcher)
            "$name=${nodes.fetchSemanticsNodes().mapIndexed { index, node ->
                "visible=${nodes[index].isDisplayed()},bounds=${node.boundsInRoot}"
            }}"
        }.joinToString(", ") + ", unmergedCreateAction=${historyActionGeometry(historyCreateAction())}" +
            ", unmergedQrAction=${historyActionGeometry(historyQrAction())}" +
            ", unmergedCreateTitle=${historyActionGeometry(hasText(label(R.string.quick_add_bill_split_title)) and hasAnyAncestor(isDialog()))}" +
            ", unmergedQrClose=${historyActionGeometry(hasContentDescription(label(R.string.billsplit_close_config)) and hasAnyAncestor(isDialog()))}"
    }

    private fun openHistoryRoute() {
        val list = hasScrollAction()
        val debtor = hasText("QA Debtor") and hasClickAction() and hasAnyAncestor(list)
        val title = hasText(english.getString(R.string.debtor_detail_title, "QA Debtor"))
        val fab = historyCreateAction()
        val qr = historyQrAction()
        val feedback = hasText(label(R.string.feedback_transaction_created)) or
            hasText(label(R.string.feedback_bill_split_created))
        val feedbackSurface = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite) and
            (feedback or hasAnyDescendant(feedback))
        val minVisiblePx = with(compose.density) { 48.dp.toPx() }
        val gutterPx = with(compose.density) { 8.dp.toPx() }
        var beforeTap = "<target not captured>"
        try {
            awaitDisplayed(hasText(label(R.string.bill_split_title)))
            assertEquals("No modal should obscure the history row", 0, displayedIndices(isDialog()).size)
            for (step in 0..6) {
                val viewportNode = awaitDisplayed(list)
                val viewport = viewportNode.fetchSemanticsNode().boundsInRoot
                val visible = displayedIndices(debtor)
                check(visible.size <= 1) { "Ambiguous debtor card" }
                var scrollForward = true
                if (visible.size == 1) {
                    val target = awaitDisplayed(debtor).assertIsEnabled()
                    val raw = target.getUnclippedBoundsInRoot()
                    val clipped = target.fetchSemanticsNode().boundsInRoot
                    val pointer = clipped.center
                    val fabNodes = compose.onAllNodes(fab, useUnmergedTree = true)
                    val fabBounds = fabNodes.fetchSemanticsNodes().mapIndexedNotNull { index, node ->
                        node.boundsInRoot.takeIf { fabNodes[index].isDisplayed() }
                    }
                    val qrNodes = compose.onAllNodes(qr, useUnmergedTree = true)
                    val qrBounds = qrNodes.fetchSemanticsNodes().mapIndexedNotNull { index, node ->
                        node.boundsInRoot.takeIf { qrNodes[index].isDisplayed() }
                    }
                    val host = compose.onAllNodes(feedbackSurface, useUnmergedTree = true)
                    val feedbackBounds = host.fetchSemanticsNodes().mapIndexedNotNull { index, node ->
                        node.boundsInRoot.takeIf { host[index].isDisplayed() }
                    }
                    beforeTap = "target=$raw, clipped=$clipped, pointer=$pointer, list=$viewport, " +
                        "fab=$fabBounds, qr=$qrBounds, feedback=$feedbackBounds, " +
                        "unmergedCreateAction=${historyActionGeometry(fab)}, unmergedQrAction=${historyActionGeometry(qr)}"
                    assertTrue(
                        "Actual create/QR action must not overlay the debtor pointer: $beforeTap",
                        fabBounds.none { it.contains(pointer) } && qrBounds.none { it.contains(pointer) },
                    )
                    assertTrue(
                        "Visible feedback needs an identifiable actual host: $beforeTap",
                        displayedIndices(feedback).isEmpty() || feedbackBounds.isNotEmpty(),
                    )
                    assertTrue(
                        "Prior feedback must not intercept history card: $beforeTap",
                        feedbackBounds.none { it.contains(pointer) },
                    )
                    val usable = clipped.width >= minVisiblePx && clipped.height >= minVisiblePx &&
                        viewport.contains(pointer)
                    if (usable) {
                        target.performTouchInput { click() }
                        awaitDisplayed(title)
                        return
                    }
                    scrollForward = pointer.y >= viewport.center.y
                }
                if (step == 6) break
                val before = viewportNode.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
                viewportNode.performTouchInput {
                    val startY = if (scrollForward) height * 0.8f else height * 0.2f
                    val endY = if (scrollForward) height * 0.2f else height * 0.8f
                    swipe(Offset(gutterPx, startY), Offset(gutterPx, endY), durationMillis = 400)
                }
                compose.waitForIdle()
                val after = awaitDisplayed(list).fetchSemanticsNode()
                    .config[SemanticsProperties.VerticalScrollAxisRange].value()
                assertTrue(
                    "History list did not reveal debtor card: $before to $after",
                    if (scrollForward) after > before else after < before,
                )
            }
            throw AssertionError("No unobstructed 48dp history card target in actual list")
        } catch (failure: Throwable) {
            throw AssertionError(
                "Actual history route did not open; beforeTap=$beforeTap; current=${runCatching {
                    historyRouteEvidence()
                }.getOrDefault("<unavailable>")}",
                failure,
            )
        }
    }

    private data class HistoryTextEvidence(
        val visible: Boolean,
        val bounds: Rect,
        val fullyUnclipped: Boolean,
        val fullLayout: Boolean,
        val detail: String,
    )

    private fun historyTextEvidence(matcher: SemanticsMatcher): List<HistoryTextEvidence> {
        val collection = compose.onAllNodes(matcher, useUnmergedTree = true)
        return collection.fetchSemanticsNodes().mapIndexed { index, node ->
            val layouts = mutableListOf<TextLayoutResult>()
            val action = node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action
            val obtained = action != null && compose.runOnIdle { action(layouts) }
            val full = obtained && layouts.isNotEmpty() && layouts.all { layout ->
                layout.lineCount > 0 && !layout.didOverflowHeight && !layout.didOverflowWidth &&
                    !layout.multiParagraph.didExceedMaxLines &&
                    (0 until layout.lineCount).none { layout.isLineEllipsized(it) }
            }
            val detail = layouts.map { layout ->
                "lines=${layout.lineCount},size=${layout.size},overflowWidth=${layout.didOverflowWidth}," +
                    "overflowHeight=${layout.didOverflowHeight},maxLines=${layout.multiParagraph.didExceedMaxLines}," +
                    "ellipsized=${(0 until layout.lineCount).count { layout.isLineEllipsized(it) }}"
            }
            HistoryTextEvidence(
                visible = collection[index].isDisplayed(),
                bounds = node.boundsInRoot,
                fullyUnclipped = node.boundsInRoot.width >= node.size.width - 2f &&
                    node.boundsInRoot.height >= node.size.height - 2f,
                fullLayout = full,
                detail = "nodeSize=${node.size}, layout=$detail",
            )
        }
    }

    private fun verifyLinkedHistoryRow(incomeId: Long) {
        val fixture = historyRows().single { it.note == "QA Link" }
        assertEquals(incomeId, fixture.reconciliationId)
        assertTrue(fixture.paid)
        assertEquals(1_100_000L, fixture.cents)
        val note = hasText("QA Link")
        val locked = hasText(label(R.string.feedback_reconciliation_locked))
        val amount = hasText(MoneyFormatter.format(Money(fixture.cents)))
        val paid = hasText(label(R.string.debt_paid))
        val fallback = hasText(label(R.string.debt_transaction_fallback))
        val list = hasScrollAction()
        val footer = clickText(R.string.action_confirm_payment)
        val gutterPx = with(compose.density) { 8.dp.toPx() }
        var sawNote = false
        var sawLocked = false
        var lastEvidence = "<not captured>"
        try {
            for (step in 0..8) {
                val viewportNode = awaitDisplayed(list)
                val viewport = viewportNode.fetchSemanticsNode().boundsInRoot
                val footerBounds = awaitDisplayed(footer).fetchSemanticsNode().boundsInRoot
                val visibleBottom = minOf(viewport.bottom, footerBounds.top)
                val visibleHeight = visibleBottom - viewport.top
                val noteEvidence = historyTextEvidence(note)
                val lockedEvidence = historyTextEvidence(locked)
                val amountEvidence = historyTextEvidence(amount)
                val owner = hasAnyDescendant(note) and hasAnyDescendant(locked) and hasAnyDescendant(amount)
                val rowOwners = historyActionGeometry(owner and !hasAnyDescendant(owner))
                lastEvidence = "viewport=$viewport,footer=$footerBounds,bottom=$visibleBottom, " +
                    "note=$noteEvidence,locked=$lockedEvidence,amount=$amountEvidence, " +
                    "paid=${historyTextEvidence(paid)},fallback=${historyTextEvidence(fallback)},rowOwners=$rowOwners"
                check(noteEvidence.size <= 1 && lockedEvidence.size <= 1) { "Ambiguous linked row text" }
                fun usable(text: HistoryTextEvidence): Boolean =
                    text.visible && text.fullyUnclipped && text.bounds.top >= viewport.top - 2f &&
                        text.bounds.bottom <= visibleBottom + 2f
                for ((kind, evidence) in listOf("note" to noteEvidence, "locked" to lockedEvidence)) {
                    for (text in evidence.filter(::usable)) {
                        assertTrue("Actual linked $kind text is truncated or lacks its layout: $text", text.fullLayout)
                        assertTrue("Actual linked $kind has no width", text.bounds.width > 0f)
                    }
                }
                sawNote = sawNote || noteEvidence.any { usable(it) && it.fullLayout }
                sawLocked = sawLocked || lockedEvidence.any { usable(it) && it.fullLayout }
                if (sawNote && sawLocked) return
                if (step == 8) break
                assertTrue("Actual list viewport cannot receive a safe scroll", visibleHeight >= with(compose.density) { 48.dp.toPx() })
                val before = viewportNode.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
                viewportNode.performTouchInput {
                    swipe(
                        Offset(gutterPx, visibleHeight * 0.8f),
                        Offset(gutterPx, visibleHeight * 0.2f),
                        durationMillis = 400,
                    )
                }
                compose.waitForIdle()
                val after = awaitDisplayed(list).fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
                assertTrue("History list did not advance to linked row: $before to $after", after > before)
            }
            throw AssertionError("Actual linked note and locked status were not both visibly reachable")
        } catch (failure: Throwable) {
            throw AssertionError(
                "Linked fixture id=${fixture.id},parent=${fixture.parentId},cents=${fixture.cents}," +
                    "paid=${fixture.paid},reconciliationId=${fixture.reconciliationId}; " +
                    "sawNote=$sawNote,sawLocked=$sawLocked; $lastEvidence",
                failure,
            )
        }
    }

    private fun verifyActualDebtorQrControl() {
        val beforeWallets = readTable("wallets")
        val qr = scrollTo(clickDescription(R.string.billsplit_setup_vietqr_short)).assertIsEnabled()
        val qrNode = qr.fetchSemanticsNode()
        val qrBounds = qrNode.boundsInRoot
        val minPx = with(compose.density) { 48.dp.toPx() }
        assertTrue("QR target must be a real fully visible 48dp action",
            qrBounds.width >= minPx && qrBounds.height >= minPx &&
                qrBounds.width >= qrNode.size.width - 2f && qrBounds.height >= qrNode.size.height - 2f)
        val create = compose.onAllNodes(historyCreateAction(), useUnmergedTree = true)
        val createBounds = create.fetchSemanticsNodes().mapIndexedNotNull { index, node ->
            node.boundsInRoot.takeIf { create[index].isDisplayed() }
        }
        assertEquals("One independent visible create action while inspecting QR", 1, createBounds.size)
        assertTrue("QR must not overlap the create action", createBounds.none { it.overlaps(qrBounds) })
        qr.performTouchInput { click() }
        val close = awaitDisplayed(clickDescription(R.string.billsplit_close_config) and hasAnyAncestor(isDialog()))
            .assertIsEnabled()
        val closeNode = close.fetchSemanticsNode()
        assertTrue("QR close must retain its visible 48dp target",
            closeNode.boundsInRoot.width >= minPx - 2f && closeNode.boundsInRoot.height >= minPx - 2f)
        close.performTouchInput { click() }
        compose.waitUntil(TIMEOUT) { displayedIndices(isDialog()).isEmpty() }
        awaitDisplayed(hasText(label(R.string.bill_split_title)))
        assertEquals("Opening and closing QR configuration must not change wallets", beforeWallets, readTable("wallets"))
    }

    private fun dialogAction(@StringRes id: Int): SemanticsMatcher =
        SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button) and clickText(id)

    private fun assertDeleteDialog(note: String, amount: String) {
        awaitDisplayed(hasText(label(R.string.confirm_delete_bill_title)))
        awaitDisplayed(hasText(english.getString(R.string.dialog_delete_confirm_format, "$note • $amount")))
        val actionBounds = listOf(R.string.action_cancel, R.string.action_delete).map { id ->
            val node = awaitDisplayed(dialogAction(id)).assertIsEnabled()
            val bounds = node.getUnclippedBoundsInRoot()
            assertTrue("Dialog action width: ${bounds.width}", bounds.width >= 48.dp)
            assertTrue("Dialog action height: ${bounds.height}", bounds.height >= 48.dp)
            val semantic = node.fetchSemanticsNode()
            assertTrue("Dialog action clipped horizontally", semantic.boundsInRoot.width >= semantic.size.width - 2f)
            assertTrue("Dialog action clipped vertically", semantic.boundsInRoot.height >= semantic.size.height - 2f)
            semantic.boundsInRoot
        }
        val cancel = actionBounds[0]
        val confirm = actionBounds[1]
        assertTrue(
            "Dialog actions overlap at large font scale",
            cancel.right <= confirm.left + 2f || confirm.right <= cancel.left + 2f ||
                cancel.bottom <= confirm.top + 2f || confirm.bottom <= cancel.top + 2f,
        )
    }

    @Test
    fun debtorHistoryKeyboardDeletesOnlySelectedUnlinkedRow() {
        require(arguments.getString("notepayJourney") == "fresh-offline-api34")
        require(arguments.getString("journeyFontScale")?.toFloat() == 2f)
        require(arguments.getString("journeyTheme") == "light")
        requireSafeTarget(0f)
        if (databaseFile.exists()) verifyPristineLedger()
        prepareFreshSettings("light")

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val config = activity.resources.configuration
                assertTrue("Need actual 320dp, got ${config.screenWidthDp}", abs(config.screenWidthDp - 320) <= 2)
                assertEquals(2f, config.fontScale, 0.01f)
            }
            awaitDisplayed(clickDescription(R.string.nav_home))
            compose.waitUntil(TIMEOUT) {
                databaseFile.isFile && runCatching { readLedger { rowCount(it, "wallets") == 1L } }.getOrDefault(false)
            }
            verifyPristineLedger()

            createLedgerTransaction("QA Link", 11_000, income = false)
            splitOne("QA Link")
            createLedgerTransaction("QA Receipt", 11_000, income = true)
            val incomeId = transactionId("QA Receipt", 11_000, "INCOME")
            openBillSplit()
            openHistoryRoute()
            click(clickText(R.string.action_confirm_payment))
            chooseActualReconciliationCandidate(incomeId)
            awaitDisplayed(hasText(label(R.string.feedback_bill_split_reconciled)))
            compose.waitUntil(TIMEOUT) {
                historyRows().singleOrNull()?.let { it.paid && it.reconciliationId == incomeId } == true
            }
            awaitDisplayed(hasText(label(R.string.bill_split_title)))
            tapRouteBack(R.string.billsplit_cd_back, clickDescription(R.string.nav_home))

            createLedgerTransaction("QA Second", 22_000, income = false)
            splitOne("QA Second")
            createLedgerTransaction("QA First", 33_000, income = false)
            splitOne("QA First")
            val before = historyRows()
            assertEquals(listOf("QA First", "QA Second", "QA Link"), before.map { it.note })
            assertEquals(listOf(3_300_000L, 2_200_000L, 1_100_000L), before.map { it.cents })
            assertEquals(listOf(null, null, incomeId), before.map { it.reconciliationId })
            assertEquals(listOf(false, false, true), before.map { it.paid })
            val transactionsBefore = readTable("transactions")
            val receiptsBefore = readTable("bill_split_create_receipts")
            assertEquals(4, transactionsBefore.size)
            assertEquals(3, receiptsBefore.size)
            val first = deleteAction("QA First", "33.000 đ")
            val second = deleteAction("QA Second", "22.000 đ")
            val locked = deleteAction("QA Link", "11.000 đ")
            val preceding = clickText(R.string.action_configure_vietqr)

            openBillSplit()
            openHistoryRoute()
            verifyLinkedHistoryRow(incomeId)
            assertEquals("Linked row must not offer Delete", 0, count(locked))
            tapRouteBack(R.string.action_back, hasText(label(R.string.bill_split_title)))
            verifyActualDebtorQrControl()
            assertEquals("QR configuration changed a split", before, historyRows())
            assertEquals(transactionsBefore, readTable("transactions"))
            assertEquals(receiptsBefore, readTable("bill_split_create_receipts"))
            openHistoryRoute()

            // After route entry no touch or SemanticsAction used at all.
            tabTo(preceding, 12, forbidden = first or second)
            keyboardPress(KeyEvent.KEYCODE_TAB)
            assertFocusedTarget(first)
            keyboardPress(KeyEvent.KEYCODE_ENTER)
            assertDeleteDialog("QA First", "33.000 đ")
            tabTo(dialogAction(R.string.action_cancel), 4)
            keyboardPress(KeyEvent.KEYCODE_ENTER)
            compose.waitUntil(TIMEOUT) { count(hasText(label(R.string.confirm_delete_bill_title))) == 0 }
            awaitFocus(first).assertIsDisplayed()
            assertEquals("Cancel changed a persisted split", before, historyRows())
            assertEquals(transactionsBefore, readTable("transactions"))

            keyboardPress(KeyEvent.KEYCODE_TAB)
            assertFocusedTarget(second)
            keyboardPress(KeyEvent.KEYCODE_ENTER)
            assertDeleteDialog("QA Second", "22.000 đ")
            tabTo(dialogAction(R.string.action_delete), 4)
            keyboardPress(KeyEvent.KEYCODE_ENTER)
            val expected = before.filterNot { it.id == before[1].id }
            compose.waitUntil(TIMEOUT) { historyRows() == expected }
            compose.waitUntil(TIMEOUT) { count(hasText(label(R.string.confirm_delete_bill_title))) == 0 }
            awaitFocus(first or clickText(R.string.action_confirm_payment)).assertIsDisplayed()
            assertEquals(0, count(second))
            assertEquals(expected, historyRows())
            assertEquals(transactionsBefore, readTable("transactions"))
            assertEquals(receiptsBefore, readTable("bill_split_create_receipts"))
            readLedger { db ->
                db.rawQuery("PRAGMA foreign_key_check", null).use { assertFalse(it.moveToFirst()) }
            }
        }
    }

    private companion object {
        const val TIMEOUT = 15_000L
        const val NOTE = "QA-100 synthetic expense"
        const val ALICE = "QA Alice"
        const val BOB = "QA Bob"
        const val EXPENSE_CENTS = 9_000_000L
        const val SPLIT_CENTS = 3_000_000L
        const val EXPENSE_VND = "90.000 đ"
    }
}
