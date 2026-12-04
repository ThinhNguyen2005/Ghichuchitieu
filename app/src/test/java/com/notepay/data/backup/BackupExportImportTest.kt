package com.notepay.data.backup

import android.content.Context
import androidx.core.content.edit
import androidx.room.Room
import androidx.room.withTransaction
import com.google.common.truth.Truth.assertThat
import com.notepay.data.datastore.AppSettingsDataStore
import com.notepay.data.datastore.BudgetSettings
import com.notepay.data.datastore.BudgetSettingsStore
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.entity.BillSplitEntity
import com.notepay.data.local.entity.DebtEntity
import com.notepay.data.local.entity.DebtPaymentEntity
import com.notepay.data.local.entity.SubscriptionEntity
import com.notepay.data.local.entity.SyncOutboxEntity
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import com.notepay.data.repository.CategoryRepositoryImpl
import com.notepay.domain.model.Category
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertFailsWith

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackupExportImportTest {

    private lateinit var context: Context
    private lateinit var database: NotePayDatabase
    private lateinit var categoryRepository: CategoryRepositoryImpl
    private lateinit var budgetSettingsStore: BudgetSettingsStore
    private lateinit var appSettingsDataStore: AppSettingsDataStore
    private lateinit var exporter: DataExporter
    private lateinit var importer: DataImporter

    @Before
    fun setup() {
        context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, NotePayDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        categoryRepository = CategoryRepositoryImpl(context)
        budgetSettingsStore = mockk {
            every { settings } returns flowOf(BudgetSettings(monthlyBudgetCents = 8_000_000_00L))
            coEvery { setMonthlyBudget(any()) } just Runs
        }
        appSettingsDataStore = mockk {
            every { themeColor } returns flowOf("ocean")
            coEvery { setThemeColor(any()) } just Runs
        }

        exporter = DataExporter(
            database = database,
            categoryRepository = categoryRepository,
            budgetSettingsStore = budgetSettingsStore,
            appSettingsDataStore = appSettingsDataStore,
            context = context,
        )
        importer = DataImporter(
            database = database,
            categoryRepository = categoryRepository,
            budgetSettingsStore = budgetSettingsStore,
            appSettingsDataStore = appSettingsDataStore,
            context = context,
        )
    }

    @After
    fun tearDown() {
        runBlocking { categoryRepository.replaceCustomCategories(emptyList()) }
        database.close()
    }

    @Test
    fun `exportToJson and importFromJson round-trip preserves wallets transactions billSplits subscriptions and custom categories`() = runTest {
        val wallet = WalletEntity(
            id = 1L,
            name = "Ví chính",
            initialBalanceCents = 1_000_000_00L,
            iconKey = "cash",
            colorKey = "primary",
            isActive = true,
            budgetLimitCents = 5_000_000_00L,
            createdAt = 1_000L,
        )
        val tx = TransactionEntity(
            id = 10L,
            amountCents = 120_000_00L,
            type = "EXPENSE",
            category = "FOOD",
            note = "Lẩu cuối tuần",
            occurredAt = 2_000L,
            walletId = 1L,
            createdAt = 2_000L,
            isAutoCapture = true,
            isInternalTransfer = true,
            transferGroupId = "grp-backup-1",
        )
        val split = BillSplitEntity(
            id = 20L,
            transactionId = 10L,
            debtorName = "Minh",
            amountCents = 60_000_00L,
            isPaid = false,
            memoCode = "NP10 MINH",
            createdAt = 2_500L,
        )
        val sub = SubscriptionEntity(
            id = 30L,
            name = "Spotify",
            amountCents = 59_000_00L,
            category = "ENTERTAINMENT",
            nextDueDate = 9_000L,
            repeatMonths = 1,
            remindDaysBefore = 2,
            note = "Gói tháng",
            isActive = true,
            createdAt = 3_000L,
        )
        val customCat = Category(
            id = "custom_pet_1",
            displayName = "Thú cưng",
            colorArgb = 0xFFE57373L,
            isIncome = false,
            isCustom = true,
            iconId = "pets",
        )

        database.walletDao().upsert(wallet)
        database.transactionDao().upsert(tx)
        database.billSplitDao().upsert(split)
        database.subscriptionDao().upsert(sub)
        categoryRepository.addCustomCategory(customCat)

        val json = exporter.exportToJson()

        // Xóa sạch DB + custom categories trước khi restore.
        database.withTransaction {
            database.billSplitDao().deleteAll()
            database.transactionDao().deleteAll()
            database.subscriptionDao().deleteAll()
            database.walletDao().deleteAll()
        }
        categoryRepository.replaceCustomCategories(emptyList())

        importer.importFromJson(json)

        assertThat(database.walletDao().getAll()).containsExactly(wallet)
        assertThat(database.transactionDao().getAll()).containsExactly(tx)
        assertThat(database.billSplitDao().getAll()).containsExactly(split)
        assertThat(database.subscriptionDao().getAll()).containsExactly(sub)
        assertThat(categoryRepository.getCategories().filter { it.isCustom }).containsExactly(customCat)
    }

    @Test
    fun `importFromJson rejects incompatible version or invalid transaction amount without wiping existing data`() = runTest {
        val existingWallet = WalletEntity(
            id = 99L,
            name = "Ví an toàn",
            initialBalanceCents = 500_000_00L,
            iconKey = "wallet",
            colorKey = "primary",
            isActive = true,
            createdAt = 1_000L,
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
            assertFailsWith<IllegalArgumentException> {
                importer.importFromJson(invalidPayload)
            }
        }

        assertThat(database.walletDao().getAll()).containsExactly(existingWallet)
    }

    @Test
    fun `round-trips multi-purpose wallet fields and imports legacy backup missing v9 keys`() = runTest {
        val goalWallet = WalletEntity(
            id = 5L,
            name = "Quỹ Nhật Bản",
            initialBalanceCents = 8_000_000_00L,
            iconKey = "savings",
            colorKey = "ocean",
            isActive = false,
            createdAt = 5_000L,
            purpose = "TRAVEL",
            targetAmountCents = 40_000_000_00L,
            targetDateEpochDay = 21_000L,
            includeInTotalBalance = false,
        )
        database.walletDao().upsert(goalWallet)

        val exportedJson = exporter.exportToJson()
        database.withTransaction { database.walletDao().deleteAll() }
        importer.importFromJson(exportedJson)

        val restored = database.walletDao().getById(5L)!!
        assertThat(restored).isEqualTo(goalWallet)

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
    fun `v2 round-trip preserves debts payments budgetSettings clears outbox habits and localizes shared rows`() = runTest {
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
            id = 30L, personName = "Minh", phoneNumber = "0901234567", type = "LEND",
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
        habitsPrefs.edit(commit = true) { putInt("old_stale_key", 99) }
        database.syncOutboxDao().upsert(
            SyncOutboxEntity("stale-op", "TRANSACTION", "10", "w-remote-1", "UPSERT", "{}", "PENDING", 0, null, 1L, 1L),
        )
        importer.importFromJson(json)

        assertThat(database.debtDao().getAllDebts()).containsExactly(debt)
        assertThat(database.debtDao().getAllPayments()).containsExactly(payment)
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
        assertThat(database.walletDao().getById(1L)!!.isShared).isFalse()
        assertThat(database.transactionDao().getById(10L)!!.syncStatus).isEqualTo("LOCAL_ONLY")
        assertThat(habitsPrefs.getInt("exported_habit", -1)).isEqualTo(7)
        assertThat(habitsPrefs.contains("old_stale_key")).isFalse()
        coVerify { budgetSettingsStore.setMonthlyBudget(8_000_000_00L) }
        coVerify { appSettingsDataStore.setThemeColor("ocean") }
    }

    @Test
    fun `importFromJson rejects version 0, invalid TransactionType, and dangling FKs`() = runTest {
        val payloads = listOf(
            """{"version": 0, "data": {"wallets": [], "transactions": []}}""",
            """{"version": 2, "data": {"wallets": [{"id": 1, "name": "W", "initialBalanceCents": 0, "iconKey": "cash", "colorKey": "primary", "isActive": true, "createdAt": 1000}], "transactions": [{"id": 1, "amountCents": 100, "type": "BOGUS", "category": "FOOD", "note": "", "occurredAt": 1000, "walletId": 1, "createdAt": 1000}]}}""",
            """{"version": 2, "data": {"wallets": [{"id": 1, "name": "W", "initialBalanceCents": 0, "iconKey": "cash", "colorKey": "primary", "isActive": true, "createdAt": 1000}], "transactions": [{"id": 1, "amountCents": 100, "type": "EXPENSE", "category": "FOOD", "note": "", "occurredAt": 1000, "walletId": 999, "createdAt": 1000}]}}""",
            """{"version": 2, "data": {"wallets": [{"id": 1, "name": "W", "initialBalanceCents": 0, "iconKey": "cash", "colorKey": "primary", "isActive": true, "createdAt": 1000}], "transactions": [], "debts": [{"id": 5, "personName": "A", "type": "LEND", "originalAmountCents": 100, "walletId": 1, "createdAt": 1000}], "debtPayments": [{"id": 6, "debtId": 999, "amountCents": 50, "paidAt": 2000}]}}""",
        )
        payloads.forEach { payload ->
            assertFailsWith<IllegalArgumentException> { importer.importFromJson(payload) }
        }
    }
}
