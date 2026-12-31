package com.notepay.data.backup

import android.content.Context
import androidx.core.content.edit
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import com.google.common.truth.Truth.assertThat
import com.notepay.data.datastore.AdvisorFeedbackStore
import com.notepay.data.datastore.AiSettingsDataStore
import com.notepay.data.datastore.AppSettingsDataStore
import com.notepay.data.datastore.BudgetSettings
import com.notepay.data.datastore.BudgetSettingsStore
import com.notepay.data.datastore.CategoryLearningStoreImpl
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.LedgerAuthority
import com.notepay.di.LedgerRestoreAdmission
import com.notepay.data.local.entity.BillSplitCreateReceiptEntity
import com.notepay.data.local.entity.BillSplitEntity
import com.notepay.data.local.entity.DebtEntity
import com.notepay.data.local.entity.DebtPaymentEntity
import com.notepay.data.local.entity.SubscriptionEntity
import com.notepay.data.local.entity.SyncOutboxEntity
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import com.notepay.data.mapper.BillSplitMapper
import com.notepay.data.repository.BillSplitRepositoryImpl
import com.notepay.data.repository.CategoryRepositoryImpl
import com.notepay.data.security.JvmAesGcmSecretCipher
import com.notepay.domain.model.Category
import com.notepay.domain.repository.CategoryLearningEntry
import com.notepay.domain.repository.CategoryLearningType
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertFailsWith

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackupExportImportTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var dataStoreScope: CoroutineScope
    private lateinit var database: NotePayDatabase
    private lateinit var categoryRepository: CategoryRepositoryImpl
    private lateinit var appSettingsDataStore: AppSettingsDataStore
    private lateinit var aiSettingsDataStore: AiSettingsDataStore
    private lateinit var budgetSettingsStore: BudgetSettingsStore
    private lateinit var advisorFeedbackStore: AdvisorFeedbackStore
    private lateinit var categoryLearningStore: CategoryLearningStoreImpl
    private lateinit var autoCaptureBackupBridge: AutoCaptureBackupBridge
    private lateinit var preferencesStore: BackupPreferencesStore
    private lateinit var exporter: DataExporter
    private lateinit var importer: DataImporter
    private val journalCipher = JvmAesGcmSecretCipher()
    private lateinit var authority: LedgerAuthority
    private val platform = object : RestorePlatformReconciler {
        override suspend fun reconcile(preferences: JSONObject?) = Unit // Controlled platform boundary only.
    }

    private suspend fun openAuthority(db: NotePayDatabase): LedgerAuthority =
        LedgerAuthority(db, Dispatchers.IO).also { it.open(it.beginBoundary()) }

    private fun portable(json: String): String = JSONObject(json)
        .put("version", BACKUP_VERSION).put("scopePolicy", BACKUP_LOCAL_SCOPE_POLICY).toString()

    private var currentAdvisorFeedbacks: Map<String, Int> = emptyMap()
    private var currentAutoCapture: AutoCaptureBackupData? = null

    @Before
    fun setup() {
        context = RuntimeEnvironment.getApplication()
        dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        database = Room.inMemoryDatabaseBuilder(context, NotePayDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(NotePayDatabase.LEDGER_CONTROL_CREATE_CALLBACK)
            .build()
        authority = runBlocking { openAuthority(database) }
        categoryRepository = CategoryRepositoryImpl(context)

        val appPrefsStore = PreferenceDataStoreFactory.create(
            scope = dataStoreScope,
            produceFile = { tempFolder.newFile("app_settings_${System.nanoTime()}.preferences_pb") },
        )
        appSettingsDataStore = AppSettingsDataStore(appPrefsStore)

        val aiPrefsStore = PreferenceDataStoreFactory.create(
            scope = dataStoreScope,
            produceFile = { tempFolder.newFile("ai_settings_${System.nanoTime()}.preferences_pb") },
        )
        aiSettingsDataStore = AiSettingsDataStore(JvmAesGcmSecretCipher(), aiPrefsStore)

        budgetSettingsStore = mockk {
            every { settings } returns flowOf(BudgetSettings(monthlyBudgetCents = 8_000_000_00L))
            coEvery { setMonthlyBudget(any()) } just Runs
        }
        advisorFeedbackStore = mockk {
            every { feedbacks } answers { flowOf(currentAdvisorFeedbacks) }
            coEvery { replaceAll(any()) } answers {
                currentAdvisorFeedbacks = firstArg()
            }
        }
        categoryLearningStore = CategoryLearningStoreImpl(context)
        autoCaptureBackupBridge = object : AutoCaptureBackupBridge(context) {
            override suspend fun read(): AutoCaptureBackupData? = currentAutoCapture
            override suspend fun restore(enabled: Boolean?, enabledPackages: Set<String>?) {
                val prev = currentAutoCapture ?: AutoCaptureBackupData(false, emptySet())
                currentAutoCapture = AutoCaptureBackupData(
                    autoCaptureEnabled = enabled ?: prev.autoCaptureEnabled,
                    enabledPackages = enabledPackages ?: prev.enabledPackages,
                )
            }
        }

        preferencesStore = BackupPreferencesStore(
            appSettingsDataStore = appSettingsDataStore,
            budgetSettingsStore = budgetSettingsStore,
            aiSettingsDataStore = aiSettingsDataStore,
            advisorFeedbackStore = advisorFeedbackStore,
            categoryLearningStore = categoryLearningStore,
            autoCaptureBackupBridge = autoCaptureBackupBridge,
            context = context,
        )
        exporter = DataExporter(
            database = database,
            categoryRepository = categoryRepository,
            preferencesStore = preferencesStore,
            context = context,
            admission = LedgerRestoreAdmission(authority),
        )
        importer = DataImporter(
            database = database,
            categoryRepository = categoryRepository,
            preferencesStore = preferencesStore,
            context = context,
            admission = LedgerRestoreAdmission(authority),
            platformReconciler = platform,
            journalCipher = journalCipher,
        )
    }

    @After
    fun tearDown() {
        runBlocking { categoryRepository.replaceCustomCategories(emptyList()) }
        context.getSharedPreferences("notepay_category_habits", Context.MODE_PRIVATE)
            .edit(commit = true) { clear() }
        database.close()
        dataStoreScope.cancel()
    }

    @Test
    fun `exportToJson and importFromJson round-trip preserves wallets transactions billSplits subscriptions and custom categories`() = runTest {
        val wallet = WalletEntity(
            scopeKey = "LOCAL",
            id = 1L, name = "Ví chính", initialBalanceCents = 1_000_000_00L,
            iconKey = "cash", colorKey = "primary", isActive = true,
            budgetLimitCents = 5_000_000_00L, createdAt = 1_000L,
        )
        val tx = TransactionEntity(
            scopeKey = "LOCAL",
            id = 10L, amountCents = 120_000_00L, type = "EXPENSE", category = "FOOD",
            note = "Lẩu cuối tuần", occurredAt = 2_000L, walletId = 1L, createdAt = 2_000L,
            isAutoCapture = true,
        )
        val incomeTx = TransactionEntity(
            scopeKey = "LOCAL",
            id = 11L, amountCents = 60_000_00L, type = "INCOME", category = "OTHER",
            note = "Minh trả tiền lẩu", occurredAt = 2_800L, walletId = 1L, createdAt = 2_800L,
        )
        val split = BillSplitEntity(
            scopeKey = "LOCAL",
            id = 20L, transactionId = 10L, debtorName = "Minh", amountCents = 60_000_00L,
            isPaid = true, memoCode = "NP10 MINH", paidAt = 2_900L, createdAt = 2_500L,
            reconciliationTxId = 11L,
        )
        val sub = SubscriptionEntity(
            id = 30L, name = "Spotify", amountCents = 59_000_00L, category = "ENTERTAINMENT",
            nextDueDate = 9_000L, repeatMonths = 1, remindDaysBefore = 2,
            note = "Gói tháng", isActive = true, createdAt = 3_000L,
        )
        val customCat = Category(
            id = "custom_pet_1", displayName = "Thú cưng", colorArgb = 0xFFE57373L,
            isIncome = false, isCustom = true, iconId = "pets",
        )

        database.walletDao().upsert(wallet)
        database.transactionDao().upsert(tx)
        database.transactionDao().upsert(incomeTx)
        database.billSplitDao().upsert(split)
        database.subscriptionDao().upsert(sub)
        categoryRepository.addCustomCategory(customCat)

        val json = exporter.exportToJson()
        for (mutation in listOf<(org.json.JSONObject) -> Unit>(
            { bad -> bad.getJSONObject("data").getJSONArray("billSplits").getJSONObject(0).put("isPaid", false) },
            { bad -> bad.getJSONObject("data").getJSONArray("billSplits").getJSONObject(0).put("amountCents", 1) },
            { bad -> bad.getJSONObject("data").getJSONArray("transactions").getJSONObject(0).put("isInternalTransfer", true) },
        )) {
            val bad = org.json.JSONObject(json)
            mutation(bad)
            assertFailsWith<IllegalArgumentException> { importer.importFromJson(bad.toString()) }
            assertThat(database.billSplitDao().getById(20L)?.reconciliationTxId).isEqualTo(11L)
        }
        database.withTransaction {
            database.billSplitDao().deleteAll()
            database.transactionDao().deleteAll()
            database.subscriptionDao().deleteAll()
            database.walletDao().deleteAll()
        }
        categoryRepository.replaceCustomCategories(emptyList())

        importer.importFromJson(json)

        assertThat(database.walletDao().getAll()).containsExactly(wallet)
        assertThat(database.transactionDao().getAll()).containsExactly(tx, incomeTx)
        assertThat(database.billSplitDao().getAll()).containsExactly(split)
        assertThat(database.billSplitDao().getById(20L)?.reconciliationTxId).isEqualTo(11L)
        assertThat(database.subscriptionDao().getAll()).containsExactly(sub)
        assertThat(categoryRepository.getCategories().filter { it.isCustom }).containsExactly(customCat)
    }

    @Test
    fun `legacy billSplit is preview only but verified local portable equivalent supports missing link and rejects dangling link`() = runTest {
        val legacyJson = """
            {
              "version": 1,
              "data": {
                "wallets": [{"id": 1, "name": "W", "initialBalanceCents": 0, "iconKey": "cash", "colorKey": "primary", "isActive": true, "createdAt": 1000}],
                "transactions": [{"id": 10, "amountCents": 50000, "type": "EXPENSE", "category": "FOOD", "note": "", "occurredAt": 1000, "walletId": 1, "createdAt": 1000}],
                "billSplits": [{"id": 20, "transactionId": 10, "debtorName": "An", "amountCents": 25000, "isPaid": true, "memoCode": "NP10", "paidAt": 2000, "createdAt": 1500}]
              }
            }
        """.trimIndent()

        assertThat(importer.importFromJson(legacyJson)).isInstanceOf(RestoreOutcome.LegacyPreview::class.java)
        assertThat(database.billSplitDao().getAll()).isEmpty()
        assertThat(importer.importFromJson(portable(legacyJson))).isEqualTo(RestoreOutcome.Complete)
        val restored = database.billSplitDao().getById(20L)
        assertThat(restored).isNotNull()
        assertThat(restored?.reconciliationTxId).isNull()

        val danglingJson = """
            {
              "version": 1,
              "data": {
                "wallets": [{"id": 1, "name": "W", "initialBalanceCents": 0, "iconKey": "cash", "colorKey": "primary", "isActive": true, "createdAt": 1000}],
                "transactions": [{"id": 10, "amountCents": 50000, "type": "EXPENSE", "category": "FOOD", "note": "", "occurredAt": 1000, "walletId": 1, "createdAt": 1000}],
                "billSplits": [{"id": 21, "transactionId": 10, "debtorName": "Bình", "amountCents": 25000, "isPaid": true, "memoCode": "NP10B", "paidAt": 2000, "createdAt": 1500, "reconciliationTxId": 999}]
              }
            }
        """.trimIndent()

        assertFailsWith<IllegalArgumentException> { importer.importFromJson(portable(danglingJson)) }
        assertThat(database.billSplitDao().getAll()).containsExactly(restored)
    }

    @Test
    fun `shared soft or hard deleted reconciliation income is retained and export rejected`() = runTest {
        val wallet = WalletEntity(
            scopeKey = "ACCOUNT:synthetic",
            id = 1L, name = "Ví chung", initialBalanceCents = 0L,
            iconKey = "cash", colorKey = "primary", isActive = true,
            isShared = true, remoteId = "shared-synthetic", syncStatus = "SYNCED", sharedRole = "OWNER", createdAt = 1_000L,
        )
        val expense = TransactionEntity(
            scopeKey = "ACCOUNT:synthetic",
            id = 10L, amountCents = 100_000_00L, type = "EXPENSE", category = "FOOD",
            note = "Lẩu nhóm", occurredAt = 2_000L, walletId = 1L, createdAt = 2_000L,
        )
        val income = TransactionEntity(
            scopeKey = "ACCOUNT:synthetic",
            id = 11L, amountCents = 100_000_00L, type = "INCOME", category = "OTHER",
            note = "Chuyển khoản trả nợ", occurredAt = 2_500L, walletId = 1L, createdAt = 2_500L,
        )
        val splitA = BillSplitEntity(
            scopeKey = "ACCOUNT:synthetic",
            id = 20L, transactionId = 10L, debtorName = "An", amountCents = 50_000_00L,
            isPaid = true, memoCode = "NP10A", paidAt = 3_000L, createdAt = 2_100L,
            reconciliationTxId = 11L,
        )
        val splitB = BillSplitEntity(
            scopeKey = "ACCOUNT:synthetic",
            id = 21L, transactionId = 10L, debtorName = "An", amountCents = 50_000_00L,
            isPaid = true, memoCode = "NP10B", paidAt = 3_000L, createdAt = 2_200L,
            reconciliationTxId = 11L,
        )

        database.walletDao().upsert(wallet)
        database.transactionDao().upsert(expense)
        database.transactionDao().upsert(income)
        database.billSplitDao().upsertAll(listOf(splitA, splitB))

        // Shared rows must not be localized into a portable backup, even if synced.
        assertFailsWith<RestoreBlockedException> { exporter.exportToJson() }
        database.transactionDao().markSoftDeleted(
            id = 11L, deletedAtEpochMs = 4_000L, updatedAtEpochMs = 4_000L, syncStatus = "SYNCED",
        )
        assertFailsWith<RestoreBlockedException> { exporter.exportToJson() }
        assertThat(database.transactionDao().getById(11L)?.deletedAtEpochMs).isEqualTo(4_000L)
        assertThat(database.billSplitDao().getAll()).containsExactly(splitA, splitB)
        database.transactionDao().upsert(income.copy(deletedAtEpochMs = null))
        database.transactionDao().delete(11L) // synthetic legacy dangling link bypass
        assertFailsWith<RestoreBlockedException> { exporter.exportToJson() }
        assertThat(database.billSplitDao().getAll()).containsExactly(splitA, splitB)
        assertThat(database.walletDao().getById(1L)).isEqualTo(wallet)
    }

    @Test
    fun localDanglingReconciliationIsNotSilentlyNulledByExport() = runTest {
        val wallet = syntheticWallet()
        val tx = syntheticTransaction()
        database.walletDao().upsert(wallet)
        database.transactionDao().upsert(tx)
        val split = BillSplitEntity(scopeKey = "LOCAL", id = 20L, transactionId = tx.id, debtorName = "Synthetic",
            amountCents = 500L, isPaid = true, paidAt = 200L, memoCode = "SYNTH", createdAt = 100L,
            reconciliationTxId = 99999L)
        database.billSplitDao().upsert(split)
        assertFailsWith<IllegalStateException> { exporter.exportToJson() }
        assertThat(database.billSplitDao().getAll()).containsExactly(split)
    }

    @Test
    fun `importFromJson rejects incompatible version or invalid transaction amount without wiping existing data`() = runTest {
        val existingWallet = WalletEntity(
            scopeKey = "LOCAL",
            id = 99L, name = "Ví an toàn", initialBalanceCents = 500_000_00L,
            iconKey = "wallet", colorKey = "primary", isActive = true, createdAt = 1_000L,
        )
        database.walletDao().upsert(existingWallet)

        val futureVersionJson = """{"version": 999, "data": {"wallets": [], "transactions": []}}"""
        val negativeAmountJson = """
            {
              "version": 1,
              "data": {
                "wallets": [{"id": 1, "name": "W", "initialBalanceCents": 0, "iconKey": "cash", "colorKey": "primary", "isActive": true, "createdAt": 1000}],
                "transactions": [{"id": 1, "amountCents": -50, "type": "EXPENSE", "category": "FOOD", "note": "", "occurredAt": 1000, "walletId": 1, "createdAt": 1000}]
              }
            }
        """.trimIndent()

        listOf(futureVersionJson, portable(negativeAmountJson)).forEach { invalidPayload ->
            assertFailsWith<IllegalArgumentException> { importer.importFromJson(invalidPayload) }
        }
        assertThat(database.walletDao().getAll()).containsExactly(existingWallet)
    }

    @Test
    fun `round-trips multi-purpose wallet fields and imports legacy backup missing v9 keys`() = runTest {
        val goalWallet = WalletEntity(
            scopeKey = "LOCAL",
            id = 5L, name = "Quỹ Nhật Bản", initialBalanceCents = 8_000_000_00L,
            iconKey = "savings", colorKey = "ocean", isActive = false, createdAt = 5_000L,
            purpose = "TRAVEL", targetAmountCents = 40_000_000_00L, targetDateEpochDay = 21_000L,
            includeInTotalBalance = false,
        )
        database.walletDao().upsert(goalWallet)

        val exportedJson = exporter.exportToJson()
        database.withTransaction { database.walletDao().deleteAll() }
        importer.importFromJson(exportedJson)
        assertThat(database.walletDao().getById(5L)).isEqualTo(goalWallet)

        val legacyJson = """
            {
              "version": 1,
              "data": {
                "wallets": [{"id": 7, "name": "Ví cũ", "initialBalanceCents": 100000, "iconKey": "cash", "colorKey": "primary", "isActive": true, "createdAt": 1000}],
                "transactions": []
              }
            }
        """.trimIndent()
        assertThat(importer.importFromJson(legacyJson)).isInstanceOf(RestoreOutcome.LegacyPreview::class.java)
        assertThat(database.walletDao().getById(5L)).isEqualTo(goalWallet)
        importer.importFromJson(portable(legacyJson))

        val importedLegacy = database.walletDao().getById(7L)!!
        assertThat(importedLegacy.purpose).isEqualTo("PERSONAL")
        assertThat(importedLegacy.targetAmountCents).isNull()
        assertThat(importedLegacy.targetDateEpochDay).isNull()
        assertThat(importedLegacy.includeInTotalBalance).isTrue()
    }

    @Test
    fun `local v4 round-trip blocks pending and confirmed unknown outbox and shared rows`() = runTest {
        appSettingsDataStore.setThemeColor("ocean")
        val wallet = WalletEntity(
            scopeKey = "LOCAL",
            id = 1L, name = "Ví chung cũ", initialBalanceCents = 1_000_000_00L,
            iconKey = "cash", colorKey = "primary", isActive = true, createdAt = 1_000L,
        )
        val tx = TransactionEntity(
            scopeKey = "LOCAL",
            id = 10L, amountCents = 200_000_00L, type = "EXPENSE", category = "OTHER",
            note = "Cho Minh vay", occurredAt = 2_000L, walletId = 1L, createdAt = 2_000L,
        )
        val debt = DebtEntity(
            scopeKey = "LOCAL",
            id = 30L, personName = "Synthetic Debtor", phoneNumber = null, type = "LEND",
            originalAmountCents = 200_000_00L, walletId = 1L, createdAt = 2_000L,
            dueDate = 9_000L, note = "Tiền ăn", isSettled = false,
        )
        val payment = DebtPaymentEntity(
            scopeKey = "LOCAL",
            id = 40L, debtId = 30L, amountCents = 50_000_00L, walletId = 1L,
            paidAt = 3_000L, note = "Trả đợt 1", transactionId = 10L,
        )
        database.walletDao().upsert(wallet)
        database.transactionDao().upsert(tx)
        database.debtDao().insertDebt(debt)
        database.debtDao().insertPayment(payment)
        val habitsPrefs = context.getSharedPreferences("notepay_category_habits", Context.MODE_PRIVATE)
        habitsPrefs.edit(commit = true) { putInt("exported_habit", 7) }

        val json = exporter.exportToJson()
        val foreignWallet = wallet.copy(remoteId = "w-remote-1", isShared = true, syncStatus = "SYNCED", sharedRole = "OWNER", scopeKey = "ACCOUNT:synthetic")
        val foreignTx = tx.copy(remoteId = "tx-remote-10", operationId = "op-10", syncStatus = "SYNCED", scopeKey = "ACCOUNT:synthetic")
        database.walletDao().upsert(foreignWallet)
        database.transactionDao().upsert(foreignTx)
        assertFailsWith<RestoreBlockedException> { exporter.exportToJson() }
        appSettingsDataStore.setThemeColor("lavender")
        habitsPrefs.edit(commit = true) { putInt("old_stale_key", 99) }
        val pending = SyncOutboxEntity("stale-op", "TRANSACTION", "10", "w-remote-1", "UPSERT", "{}", "PENDING", 0, null, 1L, 1L)
        database.syncOutboxDao().upsert(pending)
        val blocked = assertFailsWith<RestoreBlockedException> { importer.importFromJson(json) }
        assertThat(blocked.reason).isEqualTo(RestoreBlockReason.UNSAFE_LOCAL_SCOPE)
        assertThat(database.syncOutboxDao().getAll()).containsExactly(pending)
        assertThat(database.walletDao().getById(1L)).isEqualTo(foreignWallet)
        assertThat(database.transactionDao().getById(10L)).isEqualTo(foreignTx)
        assertThat(database.debtDao().getAllPayments()).containsExactly(payment)
        assertThat(appSettingsDataStore.themeColor.first()).isEqualTo("lavender")
        assertThat(habitsPrefs.getInt("old_stale_key", -1)).isEqualTo(99)

        // Confirmed legacy queue still lacks owner provenance. It must stay.
        val confirmed = pending.copy(status = SyncOutboxEntity.STATUS_SYNCED)
        database.syncOutboxDao().upsert(confirmed)
        assertFailsWith<RestoreBlockedException> { importer.importFromJson(json) }
        assertThat(database.syncOutboxDao().getAll()).containsExactly(confirmed)
        assertThat(database.walletDao().getById(1L)).isEqualTo(foreignWallet)
        assertThat(database.transactionDao().getById(10L)).isEqualTo(foreignTx)
        // Explicit fixture reset, not a production discard or promotion path.
        database.syncOutboxDao().deleteAll()
        database.walletDao().upsert(wallet)
        database.transactionDao().upsert(tx)
        importer.importFromJson(json)

        assertThat(database.debtDao().getAllDebts()).containsExactly(debt)
        assertThat(database.debtDao().getAllPayments()).containsExactly(payment)
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
        assertThat(database.walletDao().getById(1L)!!.isShared).isFalse()
        assertThat(database.transactionDao().getById(10L)!!.syncStatus).isEqualTo("LOCAL_ONLY")
        assertThat(habitsPrefs.getInt("exported_habit", -1)).isEqualTo(7)
        assertThat(habitsPrefs.contains("old_stale_key")).isFalse()
        coVerify { budgetSettingsStore.setMonthlyBudget(8_000_000_00L) }
        assertThat(appSettingsDataStore.themeColor.first()).isEqualTo("ocean")
    }

    @Test
    fun transactionRestorePredicateIncludesHiddenUnresolvedRowsButNotResolvedStates() = runTest {
        val dao = database.transactionDao()
        database.walletDao().upsert(syntheticWallet())
        val baseline = syntheticTransaction()
        assertThat(dao.hasUnresolvedForRestore()).isFalse()
        for (status in listOf("LOCAL_ONLY", "SYNCED", "PENDING", "FAILED", "QUARANTINED", "UNKNOWN")) {
            // Query must not inherit getAll()'s visible-row filter.
            for (deletedAt in listOf<Long?>(null, 99L)) {
                dao.upsert(baseline.copy(syncStatus = status, deletedAtEpochMs = deletedAt))
                assertThat(dao.hasUnresolvedForRestore()).isEqualTo(status !in setOf("LOCAL_ONLY", "SYNCED"))
            }
        }
    }

    @Test
    fun restoreRejectsEveryUnresolvedOutboxStatusAndOrphanedPendingTombstone() = runTest {
        val wallet = syntheticWallet()
        val tx = syntheticTransaction()
        database.walletDao().upsert(wallet)
        database.transactionDao().upsert(tx)
        val json = exporter.exportToJson()

        for (status in listOf("PENDING", "FAILED", "QUARANTINED", "UNKNOWN", "SYNCED")) {
            val queued = SyncOutboxEntity(
                operationId = "synthetic-op", entityType = "TRANSACTION", entityId = "10",
                walletRemoteId = "synthetic-wallet", action = "UPSERT", payloadJson = "{}",
                status = status, retryCount = 99, createdAtEpochMs = 1L, updatedAtEpochMs = 1L,
            )
            database.syncOutboxDao().upsert(queued)
            assertFailsWith<IllegalStateException> { importer.importFromJson(json) }
            assertThat(database.syncOutboxDao().getAll()).containsExactly(queued)
            assertThat(database.transactionDao().getById(tx.id)).isEqualTo(tx)
        }
        // Test fixture setup only: remove the queue to prove orphaned local
        // pending/failed records also block, including a hidden tombstone.
        database.syncOutboxDao().deleteAll()
        for (status in listOf("PENDING", "FAILED", "QUARANTINED", "UNKNOWN", "SYNCED")) {
            val tombstone = tx.copy(syncStatus = status, deletedAtEpochMs = 99L)
            database.transactionDao().upsert(tombstone)
            assertFailsWith<IllegalStateException> { importer.importFromJson(json) }
            assertThat(database.transactionDao().getById(tx.id)).isEqualTo(tombstone)
            assertThat(database.walletDao().getById(wallet.id)).isEqualTo(wallet)
        }
    }

    @Test
    fun exportRejectsHiddenParentAndPaymentLinksRatherThanCreatingUnrestorableBackup() = runTest {
        val wallet = syntheticWallet()
        val tx = syntheticTransaction()
        database.walletDao().upsert(wallet)
        database.transactionDao().upsert(tx)
        val split = BillSplitEntity(
            scopeKey = "LOCAL",
            id = 20L, transactionId = tx.id, debtorName = "Synthetic Split",
            amountCents = 500L, isPaid = false, memoCode = "SYNTH-SPLIT", createdAt = 100L,
        )
        database.billSplitDao().upsert(split)
        val baseline = exporter.exportToJson()
        importer.importFromJson(baseline)
        assertThat(database.billSplitDao().getAll()).containsExactly(split)

        // Export still excludes tombstones; linked parent cannot be represented.
        database.transactionDao().upsert(tx.copy(deletedAtEpochMs = 99L))
        val missingParent = assertFailsWith<RestoreBlockedException> { exporter.exportToJson() }
        assertThat(missingParent.reason).isEqualTo(RestoreBlockReason.UNSAFE_LOCAL_SCOPE)
        assertThat(database.billSplitDao().getAll()).containsExactly(split)
        assertThat(database.transactionDao().getById(tx.id)?.deletedAtEpochMs).isEqualTo(99L)

        database.billSplitDao().deleteAll()
        val debt = DebtEntity(
            scopeKey = "LOCAL",
            id = 30L, personName = "Synthetic Debtor", type = "BORROW", originalAmountCents = 1000L,
            walletId = wallet.id, createdAt = 100L, isSettled = false,
        )
        val payment = DebtPaymentEntity(
            scopeKey = "LOCAL",
            id = 40L, debtId = debt.id, amountCents = 500L, walletId = wallet.id,
            paidAt = 101L, transactionId = tx.id,
        )
        database.debtDao().insertDebt(debt)
        database.debtDao().insertPayment(payment)
        val missingPayment = assertFailsWith<RestoreBlockedException> { exporter.exportToJson() }
        assertThat(missingPayment.reason).isEqualTo(RestoreBlockReason.UNSAFE_LOCAL_SCOPE)
        assertThat(database.debtDao().getAllPayments()).containsExactly(payment)
        // Restore the known synthetic parent, not a real user record.
        database.transactionDao().upsert(tx)
        importer.importFromJson(exporter.exportToJson())
        assertThat(database.debtDao().getAllPayments()).containsExactly(payment)
        assertThat(database.transactionDao().getById(tx.id)).isEqualTo(tx)
    }

    @Test
    fun exportUsesOneActualRoomSnapshotWhileAnotherMutationIsQueued() = runTest {
        val firstRead = CountDownLatch(1)
        val writerAttempted = CountDownLatch(1)
        val armed = AtomicBoolean(false)
        val observed = ConcurrentLinkedQueue<String>()
        lateinit var probed: NotePayDatabase
        probed = Room.inMemoryDatabaseBuilder(context, NotePayDatabase::class.java)
            .setQueryCallback(RoomDatabase.QueryCallback { sql, _ ->
                val table = Regex("(?i)^SELECT +\\* +FROM +([a-z_]+)")
                    .find(sql.trim().replace("`", ""))?.groupValues?.get(1)?.lowercase()
                if (armed.get() && table in setOf("wallets", "transactions", "bill_splits", "subscriptions", "debts", "debt_payments")) {
                    check(probed.inTransaction()) { "Relational export query escaped transaction: " + table }
                    observed.add(checkNotNull(table))
                    if (table == "wallets") {
                        firstRead.countDown()
                        check(writerAttempted.await(10, TimeUnit.SECONDS))
                    }
                }
            }, Executor { it.run() })
            .addCallback(NotePayDatabase.LEDGER_CONTROL_CREATE_CALLBACK)
            .build()
        try {
            val probedAuthority = openAuthority(probed)
            val wallet = syntheticWallet()
            val tx = syntheticTransaction()
            probed.walletDao().upsert(wallet)
            probed.transactionDao().upsert(tx)
            val writer = async(Dispatchers.IO) {
                check(firstRead.await(10, TimeUnit.SECONDS))
                writerAttempted.countDown()
                probed.withTransaction {
                    probed.walletDao().upsert(wallet.copy(name = "After"))
                    probed.transactionDao().upsert(tx.copy(amountCents = 7000L))
                }
            }
            armed.set(true)
            val json = DataExporter(probed, categoryRepository, preferencesStore, context, LedgerRestoreAdmission(probedAuthority)).exportToJson()
            armed.set(false)
            writer.await()
            val data = JSONObject(json).getJSONObject("data")
            assertThat(data.getJSONArray("wallets").getJSONObject(0).getString("name")).isEqualTo(wallet.name)
            assertThat(data.getJSONArray("transactions").getJSONObject(0).getLong("amountCents")).isEqualTo(tx.amountCents)
            assertThat(observed).containsAtLeast("wallets", "transactions", "bill_splits", "subscriptions", "debts", "debt_payments")
            assertThat(probed.walletDao().getById(wallet.id)?.name).isEqualTo("After")
            assertThat(probed.transactionDao().getById(tx.id)?.amountCents).isEqualTo(7000L)
        } finally {
            armed.set(false)
            writerAttempted.countDown()
            firstRead.countDown()
            probed.close()
        }
    }

    @Test
    fun validRestoreRollsBackWhenSqlInsertFailsAfterDelete() = runTest {
        val fixture = seedReceiptRestoreFixture(database, authority)
        val failureMarker = "synthetic restore insert failure"
        database.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER reject_restore BEFORE INSERT ON wallets BEGIN SELECT RAISE(ABORT, '$failureMarker'); END",
        )
        val failure = assertFailsWith<Exception> { importer.importFromJson(fixture.backupJson) }
        // A bad backup or preflight guard must not masquerade as rollback evidence.
        val causes = generateSequence<Throwable>(failure) { it.cause }.mapNotNull { it.message }.toList()
        assertThat(causes.any { it.contains(failureMarker) }).isTrue()
        assertReceiptRestoreLiveState(database, fixture)

        database.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_restore")
        importer.importFromJson(fixture.backupJson)
        assertReceiptRestoreReplaced(database, fixture)
    }

    @Test
    fun cancelledRestoreRollsBackActualRoomReplacement() = runTest {
        val waitingAtInsert = CountDownLatch(1)
        val continueInsert = CountDownLatch(1)
        val armed = AtomicBoolean(false)
        val probed = Room.inMemoryDatabaseBuilder(context, NotePayDatabase::class.java)
            .setQueryCallback(RoomDatabase.QueryCallback { sql, _ ->
                if (armed.get() && sql.replace("`", "").contains("INTO wallets", ignoreCase = true)) {
                    waitingAtInsert.countDown()
                    check(continueInsert.await(10, TimeUnit.SECONDS))
                }
            }, Executor { it.run() })
            .addCallback(NotePayDatabase.LEDGER_CONTROL_CREATE_CALLBACK)
            .build()
        try {
            val probedAuthority = openAuthority(probed)
            val fixture = seedReceiptRestoreFixture(probed, probedAuthority)
            val probedImporter = DataImporter(probed, categoryRepository, preferencesStore, context,
                LedgerRestoreAdmission(probedAuthority), platform, journalCipher)
            armed.set(true)
            val restore = async(Dispatchers.IO) {
                probedImporter.importFromJson(fixture.backupJson)
            }
            try {
                withContext(Dispatchers.IO) { check(waitingAtInsert.await(10, TimeUnit.SECONDS)) }
                restore.cancel()
            } finally {
                continueInsert.countDown()
                restore.join()
            }
            armed.set(false)
            assertThat(restore.isCancelled).isTrue()
            assertReceiptRestoreLiveState(probed, fixture)

            // Retry only after the cancellation probe has been disarmed.
            probedImporter.importFromJson(fixture.backupJson)
            assertReceiptRestoreReplaced(probed, fixture)
        } finally {
            armed.set(false)
            continueInsert.countDown()
            probed.close()
        }
    }

    /**
     * Both snapshots deliberately contain the same transaction ID. A committed
     * create receipt exists for the exported split and for a live-only split.
     * Receipts are local operational state, not backup data. Any outbox row blocks replacement in v15.
     */
    private data class ReceiptRestoreFixture(
        val backupJson: String,
        val originalWallet: WalletEntity,
        val originalTransaction: TransactionEntity,
        val originalSplits: List<BillSplitEntity>,
        val liveWallet: WalletEntity,
        val liveTransaction: TransactionEntity,
        val liveSplits: List<BillSplitEntity>,
        val liveReceipts: List<BillSplitCreateReceiptEntity>,
    )

    private suspend fun seedReceiptRestoreFixture(db: NotePayDatabase, localAuthority: LedgerAuthority): ReceiptRestoreFixture {
        val originalWallet = syntheticWallet()
        val originalTransaction = syntheticTransaction()
        db.walletDao().upsert(originalWallet)
        db.transactionDao().upsert(originalTransaction)
        val repository = BillSplitRepositoryImpl(com.notepay.data.local.ScopedBillSplitAccess(db,localAuthority), BillSplitMapper(), db, Dispatchers.IO, localAuthority)
        val backupRequest = "receipt-before-export"
        val liveRequest = "receipt-after-export"
        assertThat(repository.createOnce(backupRequest, checkNotNull(localAuthority.permit.value).epoch, originalTransaction.id, listOf("Exported" to 250L))).isTrue()
        val originalSplits = db.billSplitDao().getAll()
        assertThat(originalSplits).hasSize(1)
        val backupJson = DataExporter(db, categoryRepository, preferencesStore, context, LedgerRestoreAdmission(localAuthority)).exportToJson()

        val liveWallet = originalWallet.copy(name = "Do not replace")
        val liveTransaction = originalTransaction.copy(amountCents = 8000L)
        db.walletDao().upsert(liveWallet)
        db.transactionDao().upsert(liveTransaction)
        assertThat(repository.createOnce(liveRequest, checkNotNull(localAuthority.permit.value).epoch, liveTransaction.id, listOf("Live only" to 300L))).isTrue()
        val liveSplits = db.billSplitDao().getAll()
        assertThat(liveSplits).hasSize(2)
        val liveReceipts = listOf(backupRequest, liveRequest).map { requestId ->
            requireNotNull(db.billSplitDao().getCreateReceipt(requestId))
        }
        return ReceiptRestoreFixture(
            backupJson, originalWallet, originalTransaction, originalSplits,
            liveWallet, liveTransaction, liveSplits, liveReceipts,
        )
    }

    private suspend fun assertReceiptRestoreLiveState(db: NotePayDatabase, fixture: ReceiptRestoreFixture) {
        assertThat(db.walletDao().getById(fixture.liveWallet.id)).isEqualTo(fixture.liveWallet)
        assertThat(db.transactionDao().getById(fixture.liveTransaction.id)).isEqualTo(fixture.liveTransaction)
        assertThat(db.billSplitDao().getAll()).containsExactlyElementsIn(fixture.liveSplits)
        fixture.liveReceipts.forEach { receipt ->
            assertThat(db.billSplitDao().getCreateReceipt(receipt.requestId)).isEqualTo(receipt)
        }
        assertThat(db.syncOutboxDao().getAll()).isEmpty()
    }

    private suspend fun assertReceiptRestoreReplaced(db: NotePayDatabase, fixture: ReceiptRestoreFixture) {
        assertThat(db.walletDao().getById(fixture.originalWallet.id)).isEqualTo(fixture.originalWallet)
        assertThat(db.transactionDao().getById(fixture.originalTransaction.id)).isEqualTo(fixture.originalTransaction)
        assertThat(db.billSplitDao().getAll()).containsExactlyElementsIn(fixture.originalSplits)
        // The same ID has been recreated by restore, but neither old receipt may survive.
        fixture.liveReceipts.forEach { receipt ->
            assertThat(db.billSplitDao().getCreateReceipt(receipt.requestId)).isNull()
        }
        assertThat(db.syncOutboxDao().getAll()).isEmpty()
    }

    private fun syntheticWallet() = WalletEntity(
        scopeKey = "LOCAL",
        id = 1L, name = "Before", initialBalanceCents = 10000L, iconKey = "cash",
        colorKey = "primary", isActive = true, createdAt = 100L,
    )

    private fun syntheticTransaction() = TransactionEntity(
        scopeKey = "LOCAL",
        id = 10L, amountCents = 1000L, type = "EXPENSE", category = "FOOD", note = "Synthetic",
        occurredAt = 100L, walletId = 1L, createdAt = 100L,
    )

    @Test
    fun `v4 full local backup round-trips all app settings AI flags learning store feedback and auto-capture`() = runTest {
        configureCustomPreferencesForExport()
        categoryLearningStore.learn(
            CategoryLearningEntry(
                type = CategoryLearningType.EXPENSE,
                categoryId = "COFFEE",
                normalizedNote = "highlands 45k",
                tokens = listOf("highlands", "cafe"),
            ),
        )
        currentAdvisorFeedbacks = mapOf("adv_food_high" to 1, "adv_save_more" to -1)
        currentAutoCapture = AutoCaptureBackupData(
            autoCaptureEnabled = true,
            enabledPackages = setOf("com.VCB", "com.mbmobile"),
        )

        val json = exporter.exportToJson()
        assertThat(JSONObject(json).getInt("version")).isEqualTo(BACKUP_VERSION)

        resetPreferencesToDifferentValues()
        importer.importFromJson(json)

        assertRestoredV3Preferences()
        assertThat(categoryLearningStore.findExact(CategoryLearningType.EXPENSE, "highlands 45k")?.categoryId)
            .isEqualTo("COFFEE")
        assertThat(categoryLearningStore.read(CategoryLearningType.EXPENSE, setOf("COFFEE"), setOf("highlands")).vocabularySize)
            .isEqualTo(2)
        assertThat(currentAdvisorFeedbacks).containsExactly("adv_food_high", 1, "adv_save_more", -1)
        assertThat(currentAutoCapture).isEqualTo(
            AutoCaptureBackupData(true, setOf("com.VCB", "com.mbmobile")),
        )
    }

    @Test
    fun `v4 export excludes secrets and device-local background paths while import keeps local API key`() = runTest {
        aiSettingsDataStore.setGeminiApiKey("AIza-TEST-SECRET-KEY")
        appSettingsDataStore.setHomeBackgroundCustomImage("/data/user/0/com.notepay/files/secret_bg.jpg")

        val json = exporter.exportToJson()

        assertThat(json).doesNotContain("AIza-TEST-SECRET-KEY")
        assertThat(json).doesNotContain("secret_bg.jpg")
        assertThat(JSONObject(json).getJSONObject("data").getJSONObject("preferences").getString("homeBackgroundPreset"))
            .isEqualTo("warm_silk")

        importer.importFromJson(json)
        assertThat(aiSettingsDataStore.geminiApiKey.first()).isEqualTo("AIza-TEST-SECRET-KEY")
    }

    @Test
    fun `legacy preferences preview only and invalid v4 rejected before valid local settings apply`() = runTest {
        appSettingsDataStore.setCurrencyCode("USD")
        appSettingsDataStore.setThemeMode("dark")

        val v2AndBadFieldsJson = """
            {
              "version": 2,
              "data": {
                "wallets": [],
                "transactions": [],
                "preferences": {
                  "themeColor": "emerald",
                  "themeMode": "neon_rainbow",
                  "currencyCode": "INVALID123",
                  "reminderHour": 99,
                  "reminderMinute": -5,
                  "homeBackgroundPreset": "custom",
                  "monthlyBudgetCents": 1200000
                }
              }
            }
        """.trimIndent()

        val before = appSettingsDataStore.readBackupSnapshot()
        assertThat(importer.importFromJson(v2AndBadFieldsJson)).isInstanceOf(RestoreOutcome.LegacyPreview::class.java)
        assertThat(appSettingsDataStore.readBackupSnapshot()).isEqualTo(before)
        assertFailsWith<IllegalArgumentException> { importer.importFromJson(portable(v2AndBadFieldsJson)) }
        assertThat(appSettingsDataStore.readBackupSnapshot()).isEqualTo(before)
        val corrected = JSONObject(portable(v2AndBadFieldsJson))
        corrected.getJSONObject("data").getJSONObject("preferences").apply {
            put("themeMode", "dark"); put("currencyCode", "USD"); put("reminderHour", 23); put("reminderMinute", 0)
        }
        assertThat(importer.importFromJson(corrected.toString())).isEqualTo(RestoreOutcome.Complete)

        val snapshot = appSettingsDataStore.readBackupSnapshot()
        assertThat(snapshot.themeColor).isEqualTo("emerald")
        assertThat(snapshot.themeMode).isEqualTo("dark")
        assertThat(snapshot.currencyCode).isEqualTo("USD")
        assertThat(snapshot.reminderHour).isEqualTo(23)
        assertThat(snapshot.reminderMinute).isEqualTo(0)
        assertThat(snapshot.homeBackgroundPreset).isEqualTo("warm_silk")
        coVerify { budgetSettingsStore.setMonthlyBudget(1_200_000L) }
    }

    private suspend fun configureCustomPreferencesForExport() {
        appSettingsDataStore.setThemeColor("emerald")
        appSettingsDataStore.setThemeMode("dark")
        appSettingsDataStore.setCurrencyCode("USD")
        appSettingsDataStore.setCurrencySymbolPosition("before")
        appSettingsDataStore.setCurrencyThousandSeparator("comma")
        appSettingsDataStore.setAppLanguage("en")
        appSettingsDataStore.setLiquidGlassEnabled(true)
        appSettingsDataStore.setHapticFeedbackEnabled(false)
        appSettingsDataStore.setDailyReminderEnabled(false)
        appSettingsDataStore.setReminderTime(7, 15)
        appSettingsDataStore.setBudgetAlertsEnabled(false)
        appSettingsDataStore.setWeeklyDigestEnabled(false)
        appSettingsDataStore.setHomeBackgroundPreset("aurora_mist")
        appSettingsDataStore.setHomeBackgroundBlurEnabled(true)
        appSettingsDataStore.setHomeSmartTipsDismissed(true)
        appSettingsDataStore.setHomeBalanceHidden(true)
        aiSettingsDataStore.setCloudAiEnabled(false)
        aiSettingsDataStore.setCloudModelName("gemini-3.8-flash")
        aiSettingsDataStore.setSmartReceiptAiEnabled(true)
    }

    private suspend fun resetPreferencesToDifferentValues() {
        appSettingsDataStore.setThemeColor("sand")
        appSettingsDataStore.setThemeMode("light")
        appSettingsDataStore.setCurrencyCode("VND")
        appSettingsDataStore.setCurrencySymbolPosition("after")
        appSettingsDataStore.setCurrencyThousandSeparator("dot")
        appSettingsDataStore.setAppLanguage("vi")
        appSettingsDataStore.setLiquidGlassEnabled(false)
        appSettingsDataStore.setHapticFeedbackEnabled(true)
        appSettingsDataStore.setDailyReminderEnabled(true)
        appSettingsDataStore.setReminderTime(20, 30)
        appSettingsDataStore.setBudgetAlertsEnabled(true)
        appSettingsDataStore.setWeeklyDigestEnabled(true)
        appSettingsDataStore.setHomeBackgroundPreset("warm_silk")
        appSettingsDataStore.setHomeBackgroundBlurEnabled(false)
        appSettingsDataStore.setHomeSmartTipsDismissed(false)
        appSettingsDataStore.setHomeBalanceHidden(false)
        aiSettingsDataStore.setCloudAiEnabled(true)
        aiSettingsDataStore.setCloudModelName(AiSettingsDataStore.DEFAULT_MODEL)
        aiSettingsDataStore.setSmartReceiptAiEnabled(false)
        context.getSharedPreferences("notepay_category_habits", Context.MODE_PRIVATE).edit(commit = true) { clear() }
        currentAdvisorFeedbacks = emptyMap()
        currentAutoCapture = AutoCaptureBackupData(false, emptySet())
    }

    private suspend fun assertRestoredV3Preferences() {
        val restored = appSettingsDataStore.readBackupSnapshot()
        assertThat(restored.themeColor).isEqualTo("emerald")
        assertThat(restored.themeMode).isEqualTo("dark")
        assertThat(restored.currencyCode).isEqualTo("USD")
        assertThat(restored.currencySymbolPosition).isEqualTo("before")
        assertThat(restored.currencyThousandSeparator).isEqualTo("comma")
        assertThat(restored.appLanguage).isEqualTo("en")
        assertThat(restored.liquidGlassEnabled).isTrue()
        assertThat(restored.hapticFeedbackEnabled).isFalse()
        assertThat(restored.dailyReminderEnabled).isFalse()
        assertThat(restored.reminderHour).isEqualTo(7)
        assertThat(restored.reminderMinute).isEqualTo(15)
        assertThat(restored.budgetAlertsEnabled).isFalse()
        assertThat(restored.weeklyDigestEnabled).isFalse()
        assertThat(restored.homeBackgroundPreset).isEqualTo("aurora_mist")
        assertThat(restored.homeBackgroundBlurEnabled).isTrue()
        assertThat(restored.homeSmartTipsDismissed).isTrue()
        assertThat(restored.homeBalanceHidden).isTrue()
        assertThat(aiSettingsDataStore.cloudAiEnabled.first()).isFalse()
        assertThat(aiSettingsDataStore.cloudModelName.first()).isEqualTo("gemini-3.8-flash")
        assertThat(aiSettingsDataStore.smartReceiptAiEnabled.first()).isTrue()
    }
}
