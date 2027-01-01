package com.notepay.data.backup

import android.content.Context
import android.database.sqlite.SQLiteException
import androidx.core.content.edit
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.notepay.data.datastore.AdvisorFeedbackStore
import com.notepay.data.datastore.AiSettingsDataStore
import com.notepay.data.datastore.AppSettingsDataStore
import com.notepay.data.datastore.BudgetSettings
import com.notepay.data.datastore.BudgetSettingsStore
import com.notepay.data.datastore.CategoryLearningStoreImpl
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.entity.BillSplitEntity
import com.notepay.data.local.entity.DebtCreateReceiptEntity
import com.notepay.data.local.entity.DebtEntity
import com.notepay.data.local.entity.DebtPaymentEntity
import com.notepay.data.local.entity.SubscriptionEntity
import com.notepay.data.local.entity.SyncOutboxEntity
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import com.notepay.data.repository.CategoryRepositoryImpl
import com.notepay.data.security.JvmAesGcmSecretCipher
import com.notepay.domain.model.Category
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONException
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
import java.util.UUID
import kotlin.test.assertFailsWith

/**
 * Verifies backup/restore resilience against corrupted/truncated JSON, unsupported versions,
 * broken foreign references, mid-import failures (missing late fields and SQLite trigger errors),
 * retry recovery, and file-backed database reopen durability using synthetic fixtures only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackupResilienceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var dataStoreScope: CoroutineScope
    private lateinit var dbName: String
    private lateinit var database: NotePayDatabase
    private lateinit var categoryRepository: CategoryRepositoryImpl
    private lateinit var appSettingsDataStore: AppSettingsDataStore
    private lateinit var aiSettingsDataStore: AiSettingsDataStore
    private lateinit var budgetSettingsStore: BudgetSettingsStore
    private lateinit var advisorFeedbackStore: AdvisorFeedbackStore
    private lateinit var categoryLearningStore: CategoryLearningStoreImpl
    private lateinit var preferencesStore: BackupPreferencesStore
    private lateinit var exporter: DataExporter
    private lateinit var importer: DataImporter

    private var currentMonthlyBudgetCents: Long = LIVE_BUDGET_CENTS
    private var currentAdvisorFeedbacks: Map<String, Int> = emptyMap()

    @Before
    fun setup() {
        context = RuntimeEnvironment.getApplication()
        dbName = "backup_resilience_${UUID.randomUUID()}.db"
        dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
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
            every { settings } answers { flowOf(BudgetSettings(monthlyBudgetCents = currentMonthlyBudgetCents)) }
            coEvery { setMonthlyBudget(any()) } answers {
                currentMonthlyBudgetCents = firstArg()
            }
        }
        advisorFeedbackStore = mockk {
            every { feedbacks } answers { flowOf(currentAdvisorFeedbacks) }
            coEvery { replaceAll(any()) } answers {
                currentAdvisorFeedbacks = firstArg()
            }
        }
        categoryLearningStore = CategoryLearningStoreImpl(context)
        preferencesStore = BackupPreferencesStore(
            appSettingsDataStore = appSettingsDataStore,
            budgetSettingsStore = budgetSettingsStore,
            aiSettingsDataStore = aiSettingsDataStore,
            advisorFeedbackStore = advisorFeedbackStore,
            categoryLearningStore = categoryLearningStore,
            context = context,
        )
        openDatabaseAndBindHandlers()
    }

    @After
    fun tearDown() {
        runBlocking { categoryRepository.replaceCustomCategories(emptyList()) }
        context.getSharedPreferences("notepay_category_habits", Context.MODE_PRIVATE)
            .edit(commit = true) { clear() }
        database.close()
        context.deleteDatabase(dbName)
        dataStoreScope.cancel()
    }

    @Test
    fun corruptedAndTruncatedJson_preservesLiveDatabaseCategoriesAndPreferences() = runTest {
        val live = seedLiveSnapshot()
        val payloads = listOf(
            "",
            "   ",
            "not-valid-json",
            """{"version": 3, "data": {"wallets": [""",
            """{"version": 3}""",
            """{"version": 3, "data": []}""",
            """{"version": 3, "data": {"wallets": []}}""",
            """{"version": 3, "data": {"transactions": []}}""",
        )

        payloads.forEach { payload ->
            assertFailsWith<JSONException> { importer.importFromJson(payload) }
            assertSnapshotMatches(live, expectOutboxPresent = true)
            assertLivePreferencesAndCategories()
        }
    }

    @Test
    fun unknownAndFutureVersions_areRejectedWithoutWipingLiveData() = runTest {
        val live = seedLiveSnapshot()
        val payloads = listOf(
            """{"data": {"wallets": [], "transactions": []}}""",
            """{"version": 0, "data": {"wallets": [], "transactions": []}}""",
            """{"version": -1, "data": {"wallets": [], "transactions": []}}""",
            """{"version": ${BACKUP_VERSION + 1}, "data": {"wallets": [], "transactions": []}}""",
            """{"version": 999, "data": {"wallets": [], "transactions": []}}""",
            """{"version": "abc", "data": {"wallets": [], "transactions": []}}""",
        )

        payloads.forEach { payload ->
            assertFailsWith<IllegalArgumentException> { importer.importFromJson(payload) }
            assertSnapshotMatches(live, expectOutboxPresent = true)
            assertLivePreferencesAndCategories()
        }
    }

    @Test
    fun brokenForeignReferencesAndInvalidFields_areRejectedWithoutWipingLiveData() = runTest {
        val live = seedLiveSnapshot()
        val badPayloads = buildInvalidReferenceAndFieldPayloads()

        badPayloads.forEach { payload ->
            assertFailsWith<IllegalArgumentException> { importer.importFromJson(payload) }
            assertSnapshotMatches(live, expectOutboxPresent = true)
            assertLivePreferencesAndCategories()
        }
    }

    @Test
    fun midImportMalformedLateTable_rollsBackTransactionAndAllowsRetry() = runTest {
        val live = seedLiveSnapshot()
        val malformedBillSplit = mutateValidPayload { data ->
            data.getJSONArray("billSplits").getJSONObject(0).remove("memoCode")
        }
        val malformedSubscription = mutateValidPayload { data ->
            data.getJSONArray("subscriptions").getJSONObject(0).remove("nextDueDate")
        }
        val malformedDebtPayment = mutateValidPayload { data ->
            data.getJSONArray("debtPayments").getJSONObject(0).remove("paidAt")
        }

        listOf(malformedBillSplit, malformedSubscription, malformedDebtPayment).forEach { payload ->
            assertFailsWith<JSONException> { importer.importFromJson(payload) }
            assertSnapshotMatches(live, expectOutboxPresent = true)
            assertLivePreferencesAndCategories()
        }

        reopenDatabase()
        assertSnapshotMatches(live, expectOutboxPresent = true)

        val validRetryPayload = buildValidTargetPayload(themeColor = "emerald", budgetCents = TARGET_BUDGET_CENTS)
        importer.importFromJson(validRetryPayload)
        assertTargetSnapshotRestored()
    }

    @Test
    fun simulatedSqliteFailureMidImport_rollsBackSurvivesReopenAndRetriesCleanly() = runTest {
        val live = seedLiveSnapshot()
        val targetPayload = buildValidTargetPayload(themeColor = "emerald", budgetCents = TARGET_BUDGET_CENTS)

        // Fire inside the final table insert of DataImporter's transaction, after clearExistingTables() ran.
        database.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER fail_mid_import
            BEFORE INSERT ON debt_payments
            BEGIN
                SELECT RAISE(ABORT, 'simulated mid-import failure');
            END
            """.trimIndent(),
        )

        assertFailsWith<SQLiteException> {
            importer.importFromJson(targetPayload)
        }
        assertSnapshotMatches(live, expectOutboxPresent = true)
        assertLivePreferencesAndCategories()

        reopenDatabase()
        assertSnapshotMatches(live, expectOutboxPresent = true)

        database.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_mid_import")
        importer.importFromJson(targetPayload)
        assertTargetSnapshotRestored()

        reopenDatabase()
        assertTargetSnapshotRestored()
    }

    @Test
    fun fullRoundTripWithTransfersDebtsSplitsAndOutbox_persistsConsistentBalancesAcrossReopen() = runTest {
        val seeded = seedLiveSnapshot()
        val receipt = DebtCreateReceiptEntity("local-draft", seeded.debts.single().id, "local-hash")
        database.debtDao().insertCreateReceipt(receipt)
        val exportedJson = exporter.exportToJson()
        assertThat(exportedJson).doesNotContain(receipt.draftId)
        assertThat(exportedJson).doesNotContain(receipt.payloadHash)
        val backup = JSONObject(exportedJson)
        assertThat(backup.getInt("version")).isEqualTo(BACKUP_VERSION)
        val portableData = backup.getJSONObject("data")
        // Portable backup is not a sync recovery journal: do not serialize
        // account-specific remote identity or queued mutations for replay.
        assertThat(portableData.has("syncOutbox")).isFalse()
        assertThat(portableData.has("outbox")).isFalse()
        val portableWallets = portableData.getJSONArray("wallets")
        for (i in 0 until portableWallets.length()) {
            assertThat(portableWallets.getJSONObject(i).has("remoteId")).isFalse()
            assertThat(portableWallets.getJSONObject(i).has("sharedRole")).isFalse()
        }
        val portableTransactions = portableData.getJSONArray("transactions")
        for (i in 0 until portableTransactions.length()) {
            val row = portableTransactions.getJSONObject(i)
            assertThat(row.has("operationId")).isFalse()
            assertThat(row.has("remoteId")).isFalse()
            assertThat(row.has("syncStatus")).isFalse()
        }

        val preExportStats = database.transactionDao().observeWalletStats(0L, 50_000L).first()
            .associateBy { it.walletId }

        // Mutate live state to ensure import truly replaces data rather than silently keeping it.
        appSettingsDataStore.setThemeColor("sand")
        currentMonthlyBudgetCents = 123_000L
        database.walletDao().upsert(
            WalletEntity(
                id = 500L,
                name = "Stale Wallet",
                initialBalanceCents = 999L,
                iconKey = "cash",
                colorKey = "primary",
                isActive = false,
                createdAt = 9_999L,
            ),
        )

        importer.importFromJson(exportedJson)
        assertRoundTripState(seeded, preExportStats)

        reopenDatabase()
        assertRoundTripState(seeded, preExportStats)
        // Reusing the same debt ID during restore must not revive a pre-restore draft.
        assertThat(database.debtDao().getCreateReceipt(receipt.draftId)).isEqualTo(receipt.copy(debtId = null))
    }

    @Test
    fun incompatibleLiveDebtHistoryCannotBeExportedAndIsPreserved() = runTest {
        val before = seedLiveSnapshot()
        val debt = before.debts.single()
        val payment = before.debtPayments.single()
        val linked = before.transactions.single { it.id == payment.transactionId }
        val split = before.billSplits.single()
        val scenarios = listOf(
            "edited payment transaction amount" to before.copy(
                transactions = before.transactions.map {
                    if (it == linked) it.copy(amountCents = it.amountCents + 1) else it
                },
            ),
            "total payments above principal" to before.copy(
                debts = listOf(debt.copy(originalAmountCents = payment.amountCents - 1)),
            ),
            "repayment wallet currency drift" to before.copy(
                transactions = before.transactions.map { if (it == linked) it.copy(walletId = 2L) else it },
                debtPayments = listOf(payment.copy(walletId = 2L)),
            ),
            "borrowing repayment also used as bill parent" to before.copy(
                transactions = before.transactions.map {
                    if (it == linked) it.copy(type = "EXPENSE", category = "BILL") else it
                },
                debts = listOf(debt.copy(type = "BORROW")),
                billSplits = listOf(split.copy(transactionId = linked.id)),
            ),
        )
        for ((case, snapshot) in scenarios) {
            insertLiveSnapshot(snapshot)
            assertFailsWith<IllegalArgumentException>(case) { exporter.exportToJson() }
            assertSnapshotMatches(snapshot, expectOutboxPresent = true)
            assertLivePreferencesAndCategories()
        }
    }

    @Test
    fun debtPaymentCannotShareBillReconciliationButDistinctLinksRoundTrip() = runTest {
        val before = seedLiveSnapshot()
        val payment = before.debtPayments.single()
        val linked = before.transactions.single { it.id == payment.transactionId }
        val parent = linked.copy(id = 13L, type = "EXPENSE", category = "FOOD")
        val split = before.billSplits.single().copy(
            transactionId = parent.id,
            amountCents = linked.amountCents,
            isPaid = true,
            paidAt = 2_600L,
            reconciliationTxId = linked.id,
        )
        val collision = before.copy(transactions = before.transactions + parent, billSplits = listOf(split))
        insertLiveSnapshot(collision)

        assertFailsWith<IllegalArgumentException> { exporter.exportToJson() }
        assertSnapshotMatches(collision, expectOutboxPresent = true)

        val reimbursement = linked.copy(id = 14L)
        val separateSplit = split.copy(reconciliationTxId = reimbursement.id)
        database.transactionDao().upsert(reimbursement)
        database.billSplitDao().upsert(separateSplit)
        val json = exporter.exportToJson()
        importer.importFromJson(json)
        assertThat(database.debtDao().getAllPayments()).containsExactly(payment)
        assertThat(database.billSplitDao().getAll()).containsExactly(separateSplit)
    }

    @Test
    fun repeatedIdentityInAnyFinancialTablePreservesLiveState() = runTest {
        val before = seedLiveSnapshot()
        for (table in listOf("wallets", "transactions", "billSplits", "subscriptions", "debts", "debtPayments")) {
            val payload = mutateValidPayload { data ->
                val rows = data.getJSONArray(table)
                rows.put(JSONObject(rows.getJSONObject(0).toString()))
            }
            assertFailsWith<IllegalArgumentException> { importer.importFromJson(payload) }
            assertSnapshotMatches(before, expectOutboxPresent = true)
        }
    }

    @Test
    fun invalidPaymentEconomicsCannotReplaceLiveLedger() = runTest {
        val before = seedLiveSnapshot()
        val original = exporter.exportToJson()
        fun linkedTransaction(data: JSONObject): JSONObject {
            val rows = data.getJSONArray("transactions")
            return (0 until rows.length()).map(rows::getJSONObject).single { it.getLong("id") == 10L }
        }
        val changes = listOf<Pair<String, (JSONObject) -> Unit>>(
            "wrong direction" to { linkedTransaction(it).put("type", "EXPENSE") },
            "amount mismatch" to { linkedTransaction(it).put("amountCents", 500_001L) },
            "currency mismatch" to { data ->
                data.getJSONArray("debtPayments").getJSONObject(0).put("walletId", 2L)
                linkedTransaction(data).put("walletId", 2L)
            },
            "different wallet with matching currency" to { data ->
                alternateWallet(data).put("currencyCode", "VND")
                data.getJSONArray("debtPayments").getJSONObject(0).put("walletId", 2L)
            },
            "internal transfer marker" to { linkedTransaction(it).put("isInternalTransfer", true) },
            "transfer group" to { linkedTransaction(it).put("transferGroupId", "other-transfer") },
            "payment transaction used as bill parent" to { data ->
                data.getJSONArray("debts").getJSONObject(0).put("type", "BORROW")
                linkedTransaction(data).put("type", "EXPENSE")
                data.getJSONArray("billSplits").getJSONObject(0).put("transactionId", 10L)
            },
            "payment transaction claimed by distinct debts" to { data ->
                val debts = data.getJSONArray("debts")
                debts.put(JSONObject(debts.getJSONObject(0).toString()).put("id", 41L))
                val rows = data.getJSONArray("debtPayments")
                rows.put(JSONObject(rows.getJSONObject(0).toString()).put("id", 51L).put("debtId", 41L))
            },
        )
        for ((case, change) in changes) {
            val root = JSONObject(original)
            change(root.getJSONObject("data"))
            assertFailsWith<IllegalArgumentException>(case) { importer.importFromJson(root.toString()) }
            assertSnapshotMatches(before, expectOutboxPresent = true)
        }
    }

    @Test
    fun restoresBorrowPaymentsAtExactPrincipalWithMatchingCurrencyIgnoringCase() = runTest {
        seedLiveSnapshot()
        val root = JSONObject(exporter.exportToJson())
        val data = root.getJSONObject("data")
        alternateWallet(data).put("currencyCode", "vnd")
        data.getJSONArray("debts").getJSONObject(0).put("type", "BORROW").put("isSettled", true)
        val transactions = data.getJSONArray("transactions")
        val transaction = (0 until transactions.length()).map(transactions::getJSONObject)
            .single { it.getLong("id") == 10L }
        transaction.put("type", "EXPENSE").put("walletId", 2L)
        val payments = data.getJSONArray("debtPayments")
        payments.getJSONObject(0).put("walletId", 2L)
        appendUnlinkedPayment(payments, 250_000L)

        importer.importFromJson(root.toString())

        val debt = database.debtDao().getAllDebts().single()
        assertThat(debt.type).isEqualTo("BORROW")
        assertThat(debt.isSettled).isTrue()
        val restored = database.debtDao().getAllPayments()
        assertThat(restored.sumOf { it.amountCents }).isEqualTo(debt.originalAmountCents)
        assertThat(restored.single { it.id == 50L }.transactionId).isEqualTo(10L)
        assertThat(restored.single { it.id == 51L }.transactionId).isNull()
    }

    @Test
    fun paymentsAbovePrincipalOrWithNonIntegerAmountsPreserveLiveState() = runTest {
        val before = seedLiveSnapshot()
        val original = exporter.exportToJson()
        val cases = listOf(
            Triple("one over principal", 750_000L, 250_001L),
            Triple("overflowing sum", Long.MAX_VALUE, Long.MAX_VALUE),
            Triple("fractional payment", 750_000L, 1.5),
            Triple("fractional principal", 750_000.5, 1L),
        )
        for ((case, principal, payment) in cases) {
            val root = JSONObject(original)
            val data = root.getJSONObject("data")
            data.getJSONArray("debts").getJSONObject(0).put("originalAmountCents", principal)
            appendUnlinkedPayment(data.getJSONArray("debtPayments"), payment)
            assertFailsWith<IllegalArgumentException>(case) { importer.importFromJson(root.toString()) }
            assertSnapshotMatches(before, expectOutboxPresent = true)
            assertLivePreferencesAndCategories()
        }
    }

    private fun alternateWallet(data: JSONObject): JSONObject {
        val wallets = data.getJSONArray("wallets")
        return (0 until wallets.length()).map(wallets::getJSONObject).single { it.getLong("id") == 2L }
    }

    private fun appendUnlinkedPayment(payments: JSONArray, amount: Number) {
        val payment = JSONObject(payments.getJSONObject(0).toString())
            .put("id", 51L)
            .put("amountCents", amount)
            .put("walletId", JSONObject.NULL)
            .put("transactionId", JSONObject.NULL)
        payments.put(payment)
    }

    private fun openDatabaseAndBindHandlers() {
        database = Room.databaseBuilder(context, NotePayDatabase::class.java, dbName)
            .allowMainThreadQueries()
            .build()
        exporter = DataExporter(database, categoryRepository, preferencesStore, context)
        importer = DataImporter(database, categoryRepository, preferencesStore, context)
    }

    private fun reopenDatabase() {
        database.close()
        openDatabaseAndBindHandlers()
    }

    private suspend fun seedLiveSnapshot(): DbSnapshot {
        val snapshot = buildLiveSnapshot()
        insertLiveSnapshot(snapshot)
        appSettingsDataStore.setThemeColor("ocean")
        currentMonthlyBudgetCents = LIVE_BUDGET_CENTS
        categoryRepository.replaceCustomCategories(listOf(LIVE_CATEGORY))
        return snapshot
    }

    private fun buildLiveSnapshot(): DbSnapshot = DbSnapshot(
        wallets = buildLiveWallets(),
        transactions = buildLiveTransactions(),
        billSplits = listOf(
            BillSplitEntity(
                id = 20L,
                transactionId = 11L,
                debtorName = "Synthetic User A",
                amountCents = 100_000L,
                isPaid = false,
                memoCode = "LIVE-SPLIT",
                createdAt = 2_200L,
            ),
        ),
        subscriptions = listOf(
            SubscriptionEntity(
                id = 30L,
                name = "Live Stream",
                amountCents = 59_000L,
                category = "ENTERTAINMENT",
                nextDueDate = 9_000L,
                repeatMonths = 1,
                remindDaysBefore = 3,
                createdAt = 2_300L,
            ),
        ),
        debts = listOf(
            DebtEntity(
                id = 40L,
                personName = "Synthetic User B",
                phoneNumber = "0900000001",
                type = "LEND",
                originalAmountCents = 750_000L,
                walletId = 1L,
                createdAt = 2_400L,
            ),
        ),
        debtPayments = listOf(
            DebtPaymentEntity(
                id = 50L,
                debtId = 40L,
                amountCents = 500_000L,
                walletId = 1L,
                paidAt = 2_500L,
                transactionId = 10L,
            ),
        ),
        outbox = listOf(
            SyncOutboxEntity(
                operationId = "op-live-pending",
                entityType = SyncOutboxEntity.ENTITY_TYPE_TRANSACTION,
                entityId = "11",
                walletRemoteId = "rem-live-wallet",
                action = SyncOutboxEntity.ACTION_UPSERT,
                payloadJson = "{}",
                status = SyncOutboxEntity.STATUS_PENDING,
                createdAtEpochMs = 2_100L,
                updatedAtEpochMs = 2_100L,
            ),
        ),
    )

    private fun buildLiveWallets(): List<WalletEntity> = listOf(
        WalletEntity(
            id = 1L,
            name = "Live Cash",
            initialBalanceCents = 1_000_000L,
            iconKey = "cash",
            colorKey = "primary",
            isActive = true,
            budgetLimitCents = 400_000L,
            createdAt = 1_000L,
        ),
        WalletEntity(
            id = 2L,
            name = "Live Shared USD",
            initialBalanceCents = 2_000_000L,
            iconKey = "bank",
            colorKey = "ocean",
            isActive = false,
            createdAt = 1_100L,
            walletType = "BANK",
            currencyCode = "USD",
            purpose = "SAVINGS",
            targetAmountCents = 5_000_000L,
            remoteId = "rem-live-wallet",
            isShared = true,
            syncStatus = "SYNCED",
            sharedRole = "OWNER",
        ),
    )

    private fun buildLiveTransactions(): List<TransactionEntity> = listOf(
        TransactionEntity(
            id = 10L,
            amountCents = 500_000L,
            type = "INCOME",
            category = "SALARY",
            note = "Live salary",
            occurredAt = 2_000L,
            walletId = 1L,
            createdAt = 2_000L,
        ),
        TransactionEntity(
            id = 11L,
            amountCents = 300_000L,
            type = "EXPENSE",
            category = "OTHER",
            note = "Live transfer out",
            occurredAt = 2_100L,
            walletId = 1L,
            createdAt = 2_100L,
            isInternalTransfer = true,
            transferGroupId = "grp-live-1",
            remoteId = "rem-live-11",
            operationId = "op-live-11",
            syncStatus = "PENDING",
        ),
        TransactionEntity(
            id = 12L,
            amountCents = 300_000L,
            type = "INCOME",
            category = "OTHER",
            note = "Live transfer in",
            occurredAt = 2_100L,
            walletId = 2L,
            createdAt = 2_100L,
            isInternalTransfer = true,
            transferGroupId = "grp-live-1",
            remoteId = "rem-live-12",
            operationId = "op-live-12",
            syncStatus = "SYNCED",
        ),
    )

    private suspend fun insertLiveSnapshot(snapshot: DbSnapshot) {
        snapshot.wallets.forEach { database.walletDao().upsert(it) }
        snapshot.transactions.forEach { database.transactionDao().upsert(it) }
        snapshot.billSplits.forEach { database.billSplitDao().upsert(it) }
        snapshot.subscriptions.forEach { database.subscriptionDao().upsert(it) }
        snapshot.debts.forEach { database.debtDao().insertDebt(it) }
        snapshot.debtPayments.forEach { database.debtDao().insertPayment(it) }
        snapshot.outbox.forEach { database.syncOutboxDao().upsert(it) }
    }

    private suspend fun assertSnapshotMatches(expected: DbSnapshot, expectOutboxPresent: Boolean) {
        assertThat(database.walletDao().getAll()).containsExactlyElementsIn(expected.wallets)
        assertThat(database.transactionDao().getAll()).containsExactlyElementsIn(expected.transactions)
        assertThat(database.billSplitDao().getAll()).containsExactlyElementsIn(expected.billSplits)
        assertThat(database.subscriptionDao().getAll()).containsExactlyElementsIn(expected.subscriptions)
        assertThat(database.debtDao().getAllDebts()).containsExactlyElementsIn(expected.debts)
        assertThat(database.debtDao().getAllPayments()).containsExactlyElementsIn(expected.debtPayments)
        if (expectOutboxPresent) {
            assertThat(database.syncOutboxDao().getAll()).containsExactlyElementsIn(expected.outbox)
        } else {
            assertThat(database.syncOutboxDao().getAll()).isEmpty()
        }
    }

    private suspend fun assertLivePreferencesAndCategories() {
        assertThat(appSettingsDataStore.themeColor.first()).isEqualTo("ocean")
        assertThat(currentMonthlyBudgetCents).isEqualTo(LIVE_BUDGET_CENTS)
        assertThat(categoryRepository.getCategories().filter { it.isCustom }).containsExactly(LIVE_CATEGORY)
    }

    private suspend fun assertRoundTripState(
        seeded: DbSnapshot,
        preExportStats: Map<Long, com.notepay.data.local.model.WalletStatsProjection>,
    ) {
        val postStats = database.transactionDao().observeWalletStats(0L, 50_000L).first()
            .associateBy { it.walletId }
        assertThat(postStats).isEqualTo(preExportStats)
        assertThat(database.walletDao().getAll().map { it.id }).containsExactly(1L, 2L)
        assertThat(database.walletDao().getById(2L)?.isShared).isFalse()
        assertThat(database.walletDao().getById(2L)?.syncStatus).isEqualTo("LOCAL_ONLY")
        assertThat(database.transactionDao().getByTransferGroupId("grp-live-1")).hasSize(2)
        assertThat(database.transactionDao().getById(11L)?.syncStatus).isEqualTo("LOCAL_ONLY")
        assertThat(database.billSplitDao().getAll()).containsExactlyElementsIn(seeded.billSplits)
        assertThat(database.subscriptionDao().getAll()).containsExactlyElementsIn(seeded.subscriptions)
        assertThat(database.debtDao().getAllDebts()).containsExactlyElementsIn(seeded.debts)
        assertThat(database.debtDao().getAllPayments()).containsExactlyElementsIn(seeded.debtPayments)
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
        assertLivePreferencesAndCategories()
    }

    private suspend fun assertTargetSnapshotRestored() {
        assertThat(database.walletDao().getAll().map { it.id }).containsExactly(101L)
        assertThat(database.walletDao().getById(101L)?.name).isEqualTo("Recovered Wallet")
        assertThat(database.walletDao().getById(101L)?.isShared).isFalse()
        assertThat(database.transactionDao().getAll().map { it.id }).containsExactly(201L)
        assertThat(database.billSplitDao().getByMemoCode("REC-201")?.amountCents).isEqualTo(50_000L)
        assertThat(database.subscriptionDao().getAll().single().name).isEqualTo("Recovered Sub")
        assertThat(database.debtDao().getAllDebts().single().personName).isEqualTo("Recovered User")
        assertThat(database.debtDao().getAllPayments().single().amountCents).isEqualTo(40_000L)
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
        assertThat(appSettingsDataStore.themeColor.first()).isEqualTo("emerald")
        assertThat(currentMonthlyBudgetCents).isEqualTo(TARGET_BUDGET_CENTS)
        assertThat(categoryRepository.getCategories().filter { it.isCustom }).containsExactly(TARGET_CATEGORY)
    }

    private fun buildInvalidReferenceAndFieldPayloads(): List<String> = listOf(
        """
            {
              "version": 1,
              "data": {
                "wallets": [{"id": 1, "name": "W", "initialBalanceCents": 0, "iconKey": "cash", "colorKey": "primary", "isActive": true, "createdAt": 1000}],
                "transactions": [{"id": 1, "amountCents": -50, "type": "EXPENSE", "category": "FOOD", "note": "", "occurredAt": 1000, "walletId": 1, "createdAt": 1000}]
              }
            }
        """.trimIndent(),
        mutateValidPayload { it.getJSONArray("transactions").getJSONObject(0).put("amountCents", -50L) },
        mutateValidPayload { it.getJSONArray("transactions").getJSONObject(0).put("walletId", 999L) },
        mutateValidPayload { it.getJSONArray("billSplits").getJSONObject(0).put("transactionId", 999L) },
        mutateValidPayload { it.getJSONArray("debts").getJSONObject(0).put("walletId", 999L) },
        mutateValidPayload { it.getJSONArray("debts").getJSONObject(0).put("walletId", 101.5) },
        mutateValidPayload { it.getJSONArray("debtPayments").getJSONObject(0).put("debtId", 999L) },
        mutateValidPayload { it.getJSONArray("debtPayments").getJSONObject(0).put("transactionId", 999L) },
        mutateValidPayload { it.getJSONArray("debtPayments").getJSONObject(0).put("walletId", 999L) },
        mutateValidPayload { it.getJSONArray("wallets").getJSONObject(0).put("walletType", "NON_EXISTENT") },
        mutateValidPayload { it.getJSONArray("wallets").getJSONObject(0).put("accountNature", "UNKNOWN") },
        mutateValidPayload { it.getJSONArray("transactions").getJSONObject(0).put("type", "TRANSFER") },
        mutateValidPayload { it.getJSONArray("debts").getJSONObject(0).put("type", "GIFT") },
        mutateValidPayload { it.getJSONArray("billSplits").getJSONObject(0).put("amountCents", 0L) },
        mutateValidPayload { it.getJSONArray("debts").getJSONObject(0).put("originalAmountCents", 0L) },
        mutateValidPayload { it.getJSONArray("debtPayments").getJSONObject(0).put("amountCents", -10L) },
        mutateValidPayload { it.getJSONArray("wallets").getJSONObject(0).put("name", "   ") },
        mutateValidPayload {
            val cats = it.getJSONArray("customCategories")
            cats.put(JSONObject(cats.getJSONObject(0).toString()))
        },
    )

    private fun mutateValidPayload(mutator: (JSONObject) -> Unit): String {
        val root = JSONObject(buildValidTargetPayload(themeColor = "emerald", budgetCents = TARGET_BUDGET_CENTS))
        mutator(root.getJSONObject("data"))
        return root.toString()
    }

    private fun buildValidTargetPayload(themeColor: String, budgetCents: Long): String {
        val data = JSONObject()
            .put("wallets", JSONArray().put(targetWalletJson()))
            .put("transactions", JSONArray().put(targetTransactionJson()))
            .put("billSplits", JSONArray().put(targetBillSplitJson()))
            .put("subscriptions", JSONArray().put(targetSubscriptionJson()))
            .put("debts", JSONArray().put(targetDebtJson()))
            .put("debtPayments", JSONArray().put(targetDebtPaymentJson()))
            .put("customCategories", JSONArray().put(targetCategoryJson()))
            .put(
                "preferences",
                JSONObject()
                    .put("themeColor", themeColor)
                    .put("monthlyBudgetCents", budgetCents),
            )
        return JSONObject()
            .put("version", BACKUP_VERSION)
            .put("exportedAt", "2026-12-30T00:00:00Z")
            .put("data", data)
            .toString()
    }

    private fun targetWalletJson(): JSONObject = JSONObject()
        .put("id", 101L)
        .put("name", "Recovered Wallet")
        .put("initialBalanceCents", 700_000L)
        .put("iconKey", "cash")
        .put("colorKey", "primary")
        .put("isActive", true)
        .put("createdAt", 5_000L)
        .put("walletType", "CASH")
        .put("accountNature", "ASSET")
        .put("currencyCode", "VND")
        .put("purpose", "PERSONAL")
        .put("includeInTotalBalance", true)

    private fun targetTransactionJson(): JSONObject = JSONObject()
        .put("id", 201L)
        .put("amountCents", 120_000L)
        .put("type", "EXPENSE")
        .put("category", "FOOD")
        .put("note", "Recovered dinner")
        .put("occurredAt", 5_100L)
        .put("walletId", 101L)
        .put("createdAt", 5_100L)

    private fun targetBillSplitJson(): JSONObject = JSONObject()
        .put("id", 301L)
        .put("transactionId", 201L)
        .put("debtorName", "Recovered Friend")
        .put("amountCents", 50_000L)
        .put("isPaid", false)
        .put("memoCode", "REC-201")
        .put("paidAt", JSONObject.NULL)
        .put("createdAt", 5_200L)

    private fun targetSubscriptionJson(): JSONObject = JSONObject()
        .put("id", 401L)
        .put("name", "Recovered Sub")
        .put("amountCents", 39_000L)
        .put("category", "UTILITIES")
        .put("nextDueDate", 9_500L)
        .put("repeatMonths", 1)
        .put("remindDaysBefore", 2)
        .put("note", "")
        .put("isActive", true)
        .put("createdAt", 5_300L)

    private fun targetDebtJson(): JSONObject = JSONObject()
        .put("id", 501L)
        .put("personName", "Recovered User")
        .put("phoneNumber", JSONObject.NULL)
        .put("type", "LEND")
        .put("originalAmountCents", 200_000L)
        .put("walletId", 101L)
        .put("createdAt", 5_400L)
        .put("dueDate", JSONObject.NULL)
        .put("note", "")
        .put("isSettled", false)

    private fun targetDebtPaymentJson(): JSONObject = JSONObject()
        .put("id", 601L)
        .put("debtId", 501L)
        .put("amountCents", 40_000L)
        .put("walletId", 101L)
        .put("paidAt", 5_500L)
        .put("note", "partial")
        .put("transactionId", JSONObject.NULL)

    private fun targetCategoryJson(): JSONObject = JSONObject()
        .put("id", TARGET_CATEGORY.id)
        .put("displayName", TARGET_CATEGORY.displayName)
        .put("colorArgb", TARGET_CATEGORY.colorArgb)
        .put("iconId", TARGET_CATEGORY.iconId)
        .put("isIncome", TARGET_CATEGORY.isIncome)

    private data class DbSnapshot(
        val wallets: List<WalletEntity>,
        val transactions: List<TransactionEntity>,
        val billSplits: List<BillSplitEntity>,
        val subscriptions: List<SubscriptionEntity>,
        val debts: List<DebtEntity>,
        val debtPayments: List<DebtPaymentEntity>,
        val outbox: List<SyncOutboxEntity>,
    )

    private companion object {
        const val LIVE_BUDGET_CENTS = 6_000_000_00L
        const val TARGET_BUDGET_CENTS = 9_000_000_00L

        val LIVE_CATEGORY = Category(
            id = "custom_live_1",
            displayName = "Live Custom",
            colorArgb = 0xFF4CAF50L,
            isIncome = false,
            isCustom = true,
            iconId = "pets",
        )
        val TARGET_CATEGORY = Category(
            id = "custom_recovered_1",
            displayName = "Recovered Custom",
            colorArgb = 0xFF2196F3L,
            isIncome = false,
            isCustom = true,
            iconId = "star",
        )
    }
}
