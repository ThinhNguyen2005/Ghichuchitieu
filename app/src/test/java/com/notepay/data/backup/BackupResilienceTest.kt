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
import com.notepay.data.local.LedgerAuthority
import com.notepay.di.LedgerRestoreAdmission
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
    private lateinit var autoCaptureBackupBridge: AutoCaptureBackupBridge
    private lateinit var preferencesStore: BackupPreferencesStore
    private lateinit var exporter: DataExporter
    private lateinit var importer: DataImporter
    private val journalCipher = JvmAesGcmSecretCipher()
    private lateinit var authority: LedgerAuthority
    private val platform = object : RestorePlatformReconciler {
        override suspend fun reconcile(preferences: JSONObject?) = Unit // Controlled platform boundary.
    }

    private var currentMonthlyBudgetCents: Long = LIVE_BUDGET_CENTS
    private var currentAdvisorFeedbacks: Map<String, Int> = emptyMap()
    private var currentAutoCapture: AutoCaptureBackupData? = null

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
            """{"version": "4", "data": {"wallets": [], "transactions": []}}""",
            """{"version": 4.5, "data": {"wallets": [], "transactions": []}}""",
            """{"version": null, "data": {"wallets": [], "transactions": []}}""",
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
    fun malformedLateTableRejectedBeforeWritesAndAllowsVerifiedLocalRetry() = runTest {
        val pending = seedLiveSnapshot()
        val validRetryPayload = buildValidTargetPayload(themeColor = "emerald", budgetCents = TARGET_BUDGET_CENTS)
        val live = assertPendingAndConfirmedBlockedThenSeedVerifiedLocalControl(pending, validRetryPayload)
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
            assertSnapshotMatches(live, expectOutboxPresent = false)
            assertLivePreferencesAndCategories()
        }

        reopenDatabase()
        assertSnapshotMatches(live, expectOutboxPresent = false)

        importer.importFromJson(validRetryPayload)
        assertTargetSnapshotRestored()
    }

    @Test
    fun simulatedSqliteFailureMidImport_rollsBackSurvivesReopenAndRetriesCleanly() = runTest {
        val pending = seedLiveSnapshot()
        val targetPayload = buildValidTargetPayload(themeColor = "emerald", budgetCents = TARGET_BUDGET_CENTS)
        val live = assertPendingAndConfirmedBlockedThenSeedVerifiedLocalControl(pending, targetPayload)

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

        val failure = assertFailsWith<SQLiteException> {
            importer.importFromJson(targetPayload)
        }
        val causes = generateSequence<Throwable>(failure) { it.cause }.mapNotNull { it.message }.toList()
        assertThat(causes.any { it.contains("simulated mid-import failure") }).isTrue()
        assertSnapshotMatches(live, expectOutboxPresent = false)
        assertLivePreferencesAndCategories()

        reopenDatabase()
        assertSnapshotMatches(live, expectOutboxPresent = false)

        database.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_mid_import")
        importer.importFromJson(targetPayload)
        assertTargetSnapshotRestored()

        reopenDatabase()
        assertTargetSnapshotRestored()
    }

    @Test
    fun fullRoundTripWithTransfersDebtsSplitsAndOutbox_persistsConsistentBalancesAcrossReopen() = runTest {
        val pending = seedLiveSnapshot()
        assertFailsWith<RestoreBlockedException> { exporter.exportToJson() }
        assertSnapshotMatches(pending, expectOutboxPresent = true)
        val seeded = assertPendingAndConfirmedBlockedThenSeedVerifiedLocalControl(
            pending, buildValidTargetPayload(themeColor = "emerald", budgetCents = TARGET_BUDGET_CENTS),
        )
        val exportedJson = exporter.exportToJson()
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
                scopeKey = "LOCAL",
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
    }

    /**
     * Preserve the old pending/confirmed unknown fixture, prove both are refused,
     * then construct a separate verified LOCAL synthetic positive control. This
     * direct test setup is never a supported user discard or ownership promotion.
     */
    private suspend fun assertPendingAndConfirmedBlockedThenSeedVerifiedLocalControl(
        pending: DbSnapshot,
        validPayload: String,
    ): DbSnapshot {
        val failure = assertFailsWith<RestoreBlockedException> { importer.importFromJson(validPayload) }
        assertThat(failure.reason).isEqualTo(RestoreBlockReason.UNSAFE_LOCAL_SCOPE)
        assertSnapshotMatches(pending, expectOutboxPresent = true)
        assertLivePreferencesAndCategories()

        val confirmed = pending.copy(
            transactions = pending.transactions.map { tx ->
                if (tx.syncStatus == "PENDING") tx.copy(syncStatus = "SYNCED") else tx
            },
            outbox = pending.outbox.map { it.copy(status = SyncOutboxEntity.STATUS_SYNCED) },
        )
        confirmed.transactions.forEach { database.transactionDao().upsert(it) }
        confirmed.outbox.forEach { database.syncOutboxDao().upsert(it) }
        assertFailsWith<RestoreBlockedException> { importer.importFromJson(validPayload) }
        assertFailsWith<RestoreBlockedException> { exporter.exportToJson() }
        assertSnapshotMatches(confirmed, expectOutboxPresent = true)

        // Only synthetic test fixture reset. Build known local equivalents,
        // without replaying, guessing ownership or deleting user records.
        database.syncOutboxDao().deleteAll()
        val local = pending.copy(
            wallets = pending.wallets.map { it.copy(remoteId = null, isShared = false, syncStatus = "LOCAL_ONLY",
                sharedRole = null, scopeKey = "LOCAL") },
            transactions = pending.transactions.map { it.copy(remoteId = null, operationId = null,
                syncStatus = "LOCAL_ONLY", scopeKey = "LOCAL") },
            billSplits = pending.billSplits.map { it.copy(scopeKey = "LOCAL") },
            outbox = emptyList(),
        )
        local.wallets.forEach { database.walletDao().upsert(it) }
        local.transactions.forEach { database.transactionDao().upsert(it) }
        local.billSplits.forEach { database.billSplitDao().upsert(it) }
        assertSnapshotMatches(local, expectOutboxPresent = false)
        return local
    }

    private fun openDatabaseAndBindHandlers() {
        database = Room.databaseBuilder(context, NotePayDatabase::class.java, dbName)
            .allowMainThreadQueries()
            .addCallback(NotePayDatabase.LEDGER_CONTROL_CREATE_CALLBACK)
            .build()
        authority = LedgerAuthority(database, Dispatchers.IO)
        runBlocking {
            if (database.ledgerControlDao().read()?.phase == "IDLE") authority.open(authority.beginBoundary())
        }
        exporter = DataExporter(database, categoryRepository, preferencesStore, context, LedgerRestoreAdmission(authority))
        importer = DataImporter(database, categoryRepository, preferencesStore, context, LedgerRestoreAdmission(authority), platform, journalCipher)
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
                scopeKey = "QUARANTINE",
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
                scopeKey = "LOCAL",
                id = 40L,
                personName = "Synthetic User B",
                phoneNumber = "0900000001",
                type = "LEND",
                originalAmountCents = 250_000L,
                walletId = 1L,
                createdAt = 2_400L,
            ),
        ),
        debtPayments = listOf(
            DebtPaymentEntity(
                scopeKey = "LOCAL",
                id = 50L,
                debtId = 40L,
                amountCents = 50_000L,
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
            scopeKey = "LOCAL",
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
            scopeKey = "QUARANTINE",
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
            scopeKey = "LOCAL",
            id = 10L,
            amountCents = 50_000L,
            type = "INCOME",
            category = "OTHER",
            note = "Live debt repayment",
            occurredAt = 2_000L,
            walletId = 1L,
            createdAt = 2_000L,
        ),
        TransactionEntity(
            scopeKey = "QUARANTINE",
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
            scopeKey = "QUARANTINE",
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
        assertThat(database.transactionDao().getAll().map { it.id }).containsExactly(201L, 202L)
        assertThat(database.transactionDao().getById(202L)?.amountCents).isEqualTo(40_000L)
        assertThat(database.transactionDao().getById(202L)?.type).isEqualTo("INCOME")
        assertThat(database.debtDao().getAllPayments().single().transactionId).isEqualTo(202L)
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
        mutateValidPayload { it.getJSONArray("debtPayments").getJSONObject(0).put("amountCents", 39_999L) },
        mutateValidPayload { it.getJSONArray("transactions").getJSONObject(1).put("type", "EXPENSE") },
        mutateValidPayload { it.getJSONArray("debtPayments").getJSONObject(0).put("walletId", JSONObject.NULL) },
        mutateValidPayload { it.getJSONArray("debtPayments").getJSONObject(0).put("transactionId", 201L) },
        mutateValidPayload { it.getJSONArray("transactions").getJSONObject(1).put("isInternalTransfer", true) },
        mutateValidPayload { it.getJSONArray("debtPayments").put(targetDebtPaymentJson().put("id", 602L)) },
        mutateValidPayload {
            it.getJSONArray("wallets").put(targetWalletJson().put("id", 102L).put("currencyCode", "USD"))
            it.getJSONArray("transactions").getJSONObject(1).put("walletId", 102L)
            it.getJSONArray("debtPayments").getJSONObject(0).put("walletId", 102L)
        },
        mutateValidPayload { it.getJSONArray("debtPayments").getJSONObject(0).put("scopeKey", "ACCOUNT:synthetic") },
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
            .put("transactions", JSONArray().put(targetTransactionJson()).put(
                targetTransactionJson().put("id", 202L).put("amountCents", 40_000L)
                    .put("type", "INCOME").put("note", "Recovered debt repayment")
            ))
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
            .put("scopePolicy", BACKUP_LOCAL_SCOPE_POLICY)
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
        .put("transactionId", 202L)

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
