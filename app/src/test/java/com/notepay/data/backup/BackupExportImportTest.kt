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
import com.notepay.data.local.entity.BillSplitEntity
import com.notepay.data.local.entity.DebtEntity
import com.notepay.data.local.entity.DebtPaymentEntity
import com.notepay.data.local.entity.SubscriptionEntity
import com.notepay.data.local.entity.SyncOutboxEntity
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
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

    private var currentAdvisorFeedbacks: Map<String, Int> = emptyMap()
    private var currentAutoCapture: AutoCaptureBackupData? = null

    @Before
    fun setup() {
        context = RuntimeEnvironment.getApplication()
        dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        database = Room.inMemoryDatabaseBuilder(context, NotePayDatabase::class.java)
            .allowMainThreadQueries()
            .build()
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
        )
        importer = DataImporter(
            database = database,
            categoryRepository = categoryRepository,
            preferencesStore = preferencesStore,
            context = context,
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
            id = 1L, name = "Ví chính", initialBalanceCents = 1_000_000_00L,
            iconKey = "cash", colorKey = "primary", isActive = true,
            budgetLimitCents = 5_000_000_00L, createdAt = 1_000L,
        )
        val tx = TransactionEntity(
            id = 10L, amountCents = 120_000_00L, type = "EXPENSE", category = "FOOD",
            note = "Lẩu cuối tuần", occurredAt = 2_000L, walletId = 1L, createdAt = 2_000L,
            isAutoCapture = true,
        )
        val incomeTx = TransactionEntity(
            id = 11L, amountCents = 60_000_00L, type = "INCOME", category = "OTHER",
            note = "Minh trả tiền lẩu", occurredAt = 2_800L, walletId = 1L, createdAt = 2_800L,
        )
        val split = BillSplitEntity(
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
    fun `importFromJson accepts legacy billSplit missing reconciliationTxId and rejects dangling link`() = runTest {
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

        importer.importFromJson(legacyJson)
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

        assertFailsWith<IllegalArgumentException> { importer.importFromJson(danglingJson) }
        assertThat(database.billSplitDao().getAll()).containsExactly(restored)
    }

    @Test
    fun `export and import stay restorable after hard-delete or soft-delete of shared reconciliation income`() = runTest {
        val wallet = WalletEntity(
            id = 1L, name = "Ví chung", initialBalanceCents = 0L,
            iconKey = "cash", colorKey = "primary", isActive = true,
            isShared = true, createdAt = 1_000L,
        )
        val expense = TransactionEntity(
            id = 10L, amountCents = 100_000_00L, type = "EXPENSE", category = "FOOD",
            note = "Lẩu nhóm", occurredAt = 2_000L, walletId = 1L, createdAt = 2_000L,
        )
        val income = TransactionEntity(
            id = 11L, amountCents = 100_000_00L, type = "INCOME", category = "OTHER",
            note = "Chuyển khoản trả nợ", occurredAt = 2_500L, walletId = 1L, createdAt = 2_500L,
        )
        val splitA = BillSplitEntity(
            id = 20L, transactionId = 10L, debtorName = "An", amountCents = 50_000_00L,
            isPaid = true, memoCode = "NP10A", paidAt = 3_000L, createdAt = 2_100L,
            reconciliationTxId = 11L,
        )
        val splitB = BillSplitEntity(
            id = 21L, transactionId = 10L, debtorName = "An", amountCents = 50_000_00L,
            isPaid = true, memoCode = "NP10B", paidAt = 3_000L, createdAt = 2_200L,
            reconciliationTxId = 11L,
        )

        database.walletDao().upsert(wallet)
        database.transactionDao().upsert(expense)
        database.transactionDao().upsert(income)
        database.billSplitDao().upsertAll(listOf(splitA, splitB))

        // Scenario 1: soft-delete shared income -> exporter omits income & nulls reconciliationTxId
        database.transactionDao().markSoftDeleted(
            id = 11L,
            deletedAtEpochMs = 4_000L,
            updatedAtEpochMs = 4_000L,
            syncStatus = "SYNCED",
        )
        val softDeletedJson = exporter.exportToJson()
        database.withTransaction {
            database.billSplitDao().deleteAll()
            database.transactionDao().deleteAll()
            database.walletDao().deleteAll()
        }
        importer.importFromJson(softDeletedJson)

        assertThat(database.transactionDao().getAll()).containsExactly(expense)
        val afterSoftDelete = database.billSplitDao().getAll().sortedBy { it.id }
        assertThat(afterSoftDelete).hasSize(2)
        afterSoftDelete.forEach { restored ->
            assertThat(restored.isPaid).isTrue()
            assertThat(restored.paidAt).isEqualTo(3_000L)
            assertThat(restored.reconciliationTxId).isNull()
        }

        // Scenario 2: simulated legacy dangling link after hard-delete bypassing the repository
        database.transactionDao().upsert(income.copy(deletedAtEpochMs = null))
        database.billSplitDao().upsertAll(listOf(splitA, splitB))
        database.withTransaction {
            database.transactionDao().delete(11L)
        }
        val hardDeletedJson = exporter.exportToJson()
        database.withTransaction {
            database.billSplitDao().deleteAll()
            database.transactionDao().deleteAll()
            database.walletDao().deleteAll()
        }
        importer.importFromJson(hardDeletedJson)

        assertThat(database.transactionDao().getAll()).containsExactly(expense)
        val afterHardDelete = database.billSplitDao().getAll().sortedBy { it.id }
        assertThat(afterHardDelete).hasSize(2)
        afterHardDelete.forEach { restored ->
            assertThat(restored.isPaid).isTrue()
            assertThat(restored.paidAt).isEqualTo(3_000L)
            assertThat(restored.reconciliationTxId).isNull()
        }
    }

    @Test
    fun `importFromJson rejects incompatible version or invalid transaction amount without wiping existing data`() = runTest {
        val existingWallet = WalletEntity(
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

        listOf(futureVersionJson, negativeAmountJson).forEach { invalidPayload ->
            assertFailsWith<IllegalArgumentException> { importer.importFromJson(invalidPayload) }
        }
        assertThat(database.walletDao().getAll()).containsExactly(existingWallet)
    }

    @Test
    fun `round-trips multi-purpose wallet fields and imports legacy backup missing v9 keys`() = runTest {
        val goalWallet = WalletEntity(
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
        importer.importFromJson(legacyJson)

        val importedLegacy = database.walletDao().getById(7L)!!
        assertThat(importedLegacy.purpose).isEqualTo("PERSONAL")
        assertThat(importedLegacy.targetAmountCents).isNull()
        assertThat(importedLegacy.targetDateEpochDay).isNull()
        assertThat(importedLegacy.includeInTotalBalance).isTrue()
    }

    @Test
    fun `v2 round-trip blocks pending outbox then restores only after confirmed sync`() = runTest {
        appSettingsDataStore.setThemeColor("ocean")
        val wallet = WalletEntity(
            id = 1L, name = "Ví chung cũ", initialBalanceCents = 1_000_000_00L,
            iconKey = "cash", colorKey = "primary", isActive = true, createdAt = 1_000L,
            remoteId = "w-remote-1", isShared = true, syncStatus = "SYNCED", sharedRole = "OWNER",
        )
        val tx = TransactionEntity(
            id = 10L, amountCents = 200_000_00L, type = "EXPENSE", category = "OTHER",
            note = "Cho Minh vay", occurredAt = 2_000L, walletId = 1L, createdAt = 2_000L,
            remoteId = "tx-remote-10", operationId = "op-10", syncStatus = "SYNCED",
        )
        val debt = DebtEntity(
            id = 30L, personName = "Synthetic Debtor", phoneNumber = null, type = "LEND",
            originalAmountCents = 200_000_00L, walletId = 1L, createdAt = 2_000L,
            dueDate = 9_000L, note = "Tiền ăn", isSettled = false,
        )
        val payment = DebtPaymentEntity(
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
        appSettingsDataStore.setThemeColor("lavender")
        habitsPrefs.edit(commit = true) { putInt("old_stale_key", 99) }
        val pending = SyncOutboxEntity("stale-op", "TRANSACTION", "10", "w-remote-1", "UPSERT", "{}", "PENDING", 0, null, 1L, 1L)
        database.syncOutboxDao().upsert(pending)
        val blocked = assertFailsWith<IllegalStateException> { importer.importFromJson(json) }
        assertThat(blocked.message).isEqualTo(context.getString(com.notepay.R.string.backup_restore_pending_sync_error))
        assertThat(database.syncOutboxDao().getAll()).containsExactly(pending)
        assertThat(database.walletDao().getById(1L)).isEqualTo(wallet)
        assertThat(database.transactionDao().getById(10L)).isEqualTo(tx)
        assertThat(database.debtDao().getAllPayments()).containsExactly(payment)
        assertThat(appSettingsDataStore.themeColor.first()).isEqualTo("lavender")
        assertThat(habitsPrefs.getInt("old_stale_key", -1)).isEqualTo(99)

        // Simulate confirmed sync of the synthetic queue, not a user discard.
        database.syncOutboxDao().upsert(pending.copy(status = SyncOutboxEntity.STATUS_SYNCED))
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
    fun restoreRejectsEveryUnresolvedOutboxStatusAndOrphanedPendingTombstone() = runTest {
        val wallet = syntheticWallet()
        val tx = syntheticTransaction()
        database.walletDao().upsert(wallet)
        database.transactionDao().upsert(tx)
        val json = exporter.exportToJson()

        for (status in listOf("PENDING", "FAILED", "QUARANTINED", "UNKNOWN")) {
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
        for (status in listOf("PENDING", "FAILED", "QUARANTINED", "UNKNOWN")) {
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
            id = 20L, transactionId = tx.id, debtorName = "Synthetic Split",
            amountCents = 500L, isPaid = false, memoCode = "SYNTH-SPLIT", createdAt = 100L,
        )
        database.billSplitDao().upsert(split)
        val baseline = exporter.exportToJson()
        importer.importFromJson(baseline)
        assertThat(database.billSplitDao().getAll()).containsExactly(split)

        // Export still excludes tombstones; linked parent cannot be represented.
        database.transactionDao().upsert(tx.copy(deletedAtEpochMs = 99L))
        val missingParent = assertFailsWith<IllegalStateException> { exporter.exportToJson() }
        assertThat(missingParent.message).isEqualTo(context.getString(com.notepay.R.string.backup_snapshot_link_missing))
        assertThat(database.billSplitDao().getAll()).containsExactly(split)
        assertThat(database.transactionDao().getById(tx.id)?.deletedAtEpochMs).isEqualTo(99L)

        database.billSplitDao().deleteAll()
        val debt = DebtEntity(
            id = 30L, personName = "Synthetic Debtor", type = "BORROW", originalAmountCents = 1000L,
            walletId = wallet.id, createdAt = 100L, isSettled = false,
        )
        val payment = DebtPaymentEntity(
            id = 40L, debtId = debt.id, amountCents = 500L, walletId = wallet.id,
            paidAt = 101L, transactionId = tx.id,
        )
        database.debtDao().insertDebt(debt)
        database.debtDao().insertPayment(payment)
        val missingPayment = assertFailsWith<IllegalStateException> { exporter.exportToJson() }
        assertThat(missingPayment.message).isEqualTo(context.getString(com.notepay.R.string.backup_snapshot_link_missing))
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
            .build()
        try {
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
            val json = DataExporter(probed, categoryRepository, preferencesStore, context).exportToJson()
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
        val original = syntheticWallet()
        val tx = syntheticTransaction()
        database.walletDao().upsert(original)
        database.transactionDao().upsert(tx)
        val json = exporter.exportToJson()
        val live = original.copy(name = "Do not replace")
        database.walletDao().upsert(live)
        database.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER reject_restore BEFORE INSERT ON wallets BEGIN SELECT RAISE(ABORT, 'synthetic restore failure'); END",
        )
        assertFailsWith<Exception> { importer.importFromJson(json) }
        assertThat(database.walletDao().getById(live.id)).isEqualTo(live)
        assertThat(database.transactionDao().getById(tx.id)).isEqualTo(tx)
        database.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_restore")
        importer.importFromJson(json)
        assertThat(database.walletDao().getById(original.id)).isEqualTo(original)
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
            .build()
        try {
            val original = syntheticWallet()
            val tx = syntheticTransaction()
            probed.walletDao().upsert(original)
            probed.transactionDao().upsert(tx)
            val json = DataExporter(probed, categoryRepository, preferencesStore, context).exportToJson()
            val live = original.copy(name = "Live wallet")
            probed.walletDao().upsert(live)
            val liveTx = tx.copy(amountCents = 8000L)
            probed.transactionDao().upsert(liveTx)
            armed.set(true)
            val restore = async(Dispatchers.IO) {
                DataImporter(probed, categoryRepository, preferencesStore, context).importFromJson(json)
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
            assertThat(probed.walletDao().getById(live.id)).isEqualTo(live)
            assertThat(probed.transactionDao().getById(liveTx.id)).isEqualTo(liveTx)
        } finally {
            armed.set(false)
            continueInsert.countDown()
            probed.close()
        }
    }

    private fun syntheticWallet() = WalletEntity(
        id = 1L, name = "Before", initialBalanceCents = 10000L, iconKey = "cash",
        colorKey = "primary", isActive = true, createdAt = 100L,
    )

    private fun syntheticTransaction() = TransactionEntity(
        id = 10L, amountCents = 1000L, type = "EXPENSE", category = "FOOD", note = "Synthetic",
        occurredAt = 100L, walletId = 1L, createdAt = 100L,
    )

    @Test
    fun `v3 full backup round-trips all app settings AI flags learning store feedback and auto-capture`() = runTest {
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
    fun `v3 export excludes secrets and device-local background paths while import keeps local API key`() = runTest {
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
    fun `v2 compatibility and invalid preference sanitization work safely`() = runTest {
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

        importer.importFromJson(v2AndBadFieldsJson)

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
