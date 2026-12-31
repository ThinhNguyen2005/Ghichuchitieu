package com.notepay.data.backup

import android.content.Context
import androidx.core.content.edit
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.notepay.data.datastore.AdvisorFeedbackStore
import com.notepay.data.datastore.AiSettingsDataStore
import com.notepay.data.datastore.AppSettingsDataStore
import com.notepay.data.datastore.BudgetSettingsStore
import com.notepay.data.datastore.CategoryLearningStoreImpl
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.LedgerAuthority
import com.notepay.di.LedgerRestoreAdmission
import com.notepay.data.local.entity.SyncOutboxEntity
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import com.notepay.data.mapper.BillSplitMapper
import com.notepay.data.repository.BillSplitRepositoryImpl
import com.notepay.data.repository.CategoryRepositoryImpl
import com.notepay.data.security.JvmAesGcmSecretCipher
import com.notepay.domain.model.StaleLedgerDraftException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import java.util.UUID
import kotlin.test.assertFailsWith

/**
 * Real on-disk Room, AppSettings DataStore, custom categories and staged
 * LedgerAuthority admission. Auto-capture/platform failure timing is controlled;
 * this is NOT evidence of actual owner/worker/device/process-kill behavior.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RestoreLifecycleV15Test {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var context: Context
    private lateinit var dbName: String
    private lateinit var database: NotePayDatabase
    private lateinit var storeScope: CoroutineScope
    private lateinit var settings: AppSettingsDataStore
    private lateinit var categories: CategoryRepositoryImpl
    private lateinit var preferences: BackupPreferencesStore
    private lateinit var importer: DataImporter
    private val journalCipher = JvmAesGcmSecretCipher()
    private lateinit var exporter: DataExporter
    private lateinit var authority: LedgerAuthority
    private lateinit var admission: RestoreAdmission
    private var failCapture = false
    private var captureCalls = 0
    private var failPlatform = false
    private var platformCalls = 0
    private val platform = object : RestorePlatformReconciler {
        override suspend fun reconcile(preferences: JSONObject?) {
            platformCalls++
            if (failPlatform) {
                failPlatform = false
                error("synthetic platform fault")
            }
        }
    }

    @Before
    fun setup() {
        context = RuntimeEnvironment.getApplication()
        dbName = "restore_phase_${UUID.randomUUID()}.db"
        storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val appPrefs = PreferenceDataStoreFactory.create(
            scope = storeScope, produceFile = { temp.newFile("v15_app.preferences_pb") },
        )
        val aiPrefs = PreferenceDataStoreFactory.create(
            scope = storeScope, produceFile = { temp.newFile("v15_ai.preferences_pb") },
        )
        settings = AppSettingsDataStore(appPrefs)
        categories = CategoryRepositoryImpl(context)
        preferences = BackupPreferencesStore(
            appSettingsDataStore = settings,
            budgetSettingsStore = BudgetSettingsStore(context),
            aiSettingsDataStore = AiSettingsDataStore(JvmAesGcmSecretCipher(), aiPrefs),
            advisorFeedbackStore = AdvisorFeedbackStore(context),
            categoryLearningStore = CategoryLearningStoreImpl(context),
            autoCaptureBackupBridge = object : AutoCaptureBackupBridge(context) {
                override suspend fun read(): AutoCaptureBackupData? = null
                override suspend fun restore(enabled: Boolean?, enabledPackages: Set<String>?) {
                    captureCalls++
                    if (failCapture) {
                        failCapture = false
                        error("synthetic settings fault")
                    }
                }
            },
            context = context,
        )
        openDatabase()
    }

    @After
    fun cleanup() {
        database.close()
        context.deleteDatabase(dbName)
        context.getSharedPreferences("notepay_custom_categories", Context.MODE_PRIVATE).edit(commit = true) { clear() }
        context.getSharedPreferences("notepay_category_habits", Context.MODE_PRIVATE).edit(commit = true) { clear() }
        storeScope.cancel()
    }

    @Test
    fun settingsFailureAfterLedgerCommitReturnsPartial_thenRoomReopenResumesSettingsAndRejectsOldDraft() = runTest {
        val epoch = seedLive()
        failCapture = true
        val outcome = importer.importFromJson(payload())
        assertThat(outcome).isEqualTo(RestoreOutcome.Pending(RestorePhase.LEDGER_COMMITTED))
        val restoredEpoch = importer.status().first
        assertThat(restoredEpoch).isNotEqualTo(epoch)
        assertThat(database.transactionDao().getById(11L)?.amountCents).isEqualTo(2000L)
        assertThat(database.billSplitDao().getCreateReceipt("old-request")).isNull()
        assertThat(settings.readBackupSnapshot().themeMode).isEqualTo("dark")
        assertThat(categories.getCategories().map { it.id }).contains("restored-category")
        assertThat(platformCalls).isEqualTo(0)
        assertThat(authority.permit.value).isNull()
        val blocked = assertFailsWith<RestoreBlockedException> { exporter.exportToJson() }
        assertThat(blocked.reason).isEqualTo(RestoreBlockReason.RESTORE_PENDING)
        assertFailsWith<RestoreBlockedException> { importer.importFromJson(payload()) }
        reopen()
        assertThat(importer.status()).isEqualTo(restoredEpoch to RestorePhase.LEDGER_COMMITTED)
        assertThat(importer.resumePending()).isEqualTo(RestoreOutcome.Complete)
        assertThat(importer.status()).isEqualTo(restoredEpoch to RestorePhase.IDLE)
        assertThat(database.ledgerControlDao().read()?.settingsPayload).isNull()
        assertThat(captureCalls).isEqualTo(2)
        assertThat(platformCalls).isEqualTo(1)
        val repository = BillSplitRepositoryImpl(com.notepay.data.local.ScopedBillSplitAccess(database,authority), BillSplitMapper(), database, Dispatchers.IO, authority)
        // Same parent ID, same old request, even AFTER recovery: never rebind old epoch.
        assertFailsWith<StaleLedgerDraftException> {
            repository.createOnce("old-request", epoch, 11L, listOf("Old" to 100L))
        }
        assertThat(database.billSplitDao().getAll()).isEmpty()
        assertThat(repository.createOnce("new-request", restoredEpoch, 11L, listOf("New" to 100L))).isTrue()
        assertThat(repository.createOnce("new-request", restoredEpoch, 11L, listOf("New" to 100L))).isTrue()
        assertThat(database.billSplitDao().getAll()).hasSize(1)
    }

    @Test
    fun platformFailureIsSettingsAppliedPartial_andRetryDoesNotReplayDurableStoresOrLedger() = runTest {
        val epoch = seedLive()
        failPlatform = true
        assertThat(importer.importFromJson(payload())).isEqualTo(RestoreOutcome.Pending(RestorePhase.SETTINGS_APPLIED))
        val rotated = importer.status().first
        assertThat(rotated).isNotEqualTo(epoch)
        assertThat(captureCalls).isEqualTo(1)
        reopen()
        assertThat(importer.status()).isEqualTo(rotated to RestorePhase.SETTINGS_APPLIED)
        assertThat(importer.resumePending()).isEqualTo(RestoreOutcome.Complete)
        assertThat(captureCalls).isEqualTo(1)
        assertThat(platformCalls).isEqualTo(2)
        assertThat(database.transactionDao().getById(11L)?.amountCents).isEqualTo(2000L)
        assertThat(importer.status()).isEqualTo(rotated to RestorePhase.IDLE)
    }

    @Test
    fun foreignOrConfirmedLegacyQueueBlocksReplacementAndExportWithoutChangingLiveLedger() = runTest {
        val epoch = seedLive()
        val foreign = WalletEntity(
            id = 2, name = "Synthetic foreign", initialBalanceCents = 500,
            iconKey = "wallet", colorKey = "green", createdAt = 1,
            remoteId = "remote-synthetic", isShared = true, syncStatus = "SYNCED", scopeKey = "ACCOUNT:FOREIGN",
        )
        database.walletDao().upsert(foreign)
        assertFailsWith<RestoreBlockedException> { importer.importFromJson(payload()) }
        // A safe refusal must reopen LOCAL admission, not merely change the exception type.
        assertThat(authority.permit.value?.epoch).isEqualTo(epoch)
        val blocked = assertFailsWith<RestoreBlockedException> { exporter.exportToJson() }
        assertThat(blocked.reason).isEqualTo(RestoreBlockReason.UNSAFE_LOCAL_SCOPE)
        assertThat(database.walletDao().getById(2L)).isEqualTo(foreign)
        assertThat(importer.status()).isEqualTo(epoch to RestorePhase.IDLE)
        // Delete only synthetic foreign fixture, then verify even confirmed unknown queue blocks.
        database.walletDao().delete(2)
        val queue = SyncOutboxEntity(
            operationId = "synthetic-confirmed", entityType = "TRANSACTION", entityId = "999",
            walletRemoteId = "unknown", action = "UPSERT", payloadJson = "{}", status = "SYNCED",
            createdAtEpochMs = 1, updatedAtEpochMs = 2, scopeKey = "QUARANTINE",
        )
        database.syncOutboxDao().upsert(queue)
        assertFailsWith<RestoreBlockedException> { importer.importFromJson(payload()) }
        assertFailsWith<RestoreBlockedException> { exporter.exportToJson() }
        assertThat(database.syncOutboxDao().getByOperationId(queue.operationId)).isEqualTo(queue)
        assertThat(database.transactionDao().getById(11L)?.amountCents).isEqualTo(1000L)
        assertThat(database.billSplitDao().getCreateReceipt("old-request")).isNotNull()
        assertThat(importer.status()).isEqualTo(epoch to RestorePhase.IDLE)
    }

    @Test
    fun oldFileIsReadOnlyPreviewAndInvalidV4SettingsFailBeforeLedgerCommit() = runTest {
        val epoch = seedLive()
        for (version in 1..3) {
            val old = JSONObject(payload()).put("version", version).apply { remove("scopePolicy") }
            assertThat(importer.importFromJson(old.toString()))
                .isInstanceOf(RestoreOutcome.LegacyPreview::class.java)
        }
        val invalid = JSONObject(payload())
        invalid.getJSONObject("data").getJSONObject("preferences").put("reminderHour", 999)
        assertFailsWith<IllegalArgumentException> { importer.importFromJson(invalid.toString()) }
        assertThat(importer.status()).isEqualTo(epoch to RestorePhase.IDLE)
        assertThat(database.transactionDao().getById(11L)?.amountCents).isEqualTo(1000L)
        assertThat(database.billSplitDao().getCreateReceipt("old-request")).isNotNull()
        assertThat(captureCalls).isEqualTo(0)
        assertThat(platformCalls).isEqualTo(0)
    }

    @Test
    fun lateSqlTriggerAbortsLedgerAndEpochTogether_thenCleanLocalRetrySucceeds() = runTest {
        val epoch = seedLive()
        database.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER abort_restore BEFORE INSERT ON transactions WHEN NEW.amount_cents=2000 " +
                "BEGIN SELECT RAISE(ABORT,'synthetic restore fault'); END",
        )
        assertFailsWith<Exception> { importer.importFromJson(payload()) }
        assertThat(importer.status()).isEqualTo(epoch to RestorePhase.IDLE)
        assertThat(database.transactionDao().getById(11L)?.amountCents).isEqualTo(1000L)
        assertThat(database.billSplitDao().getCreateReceipt("old-request")).isNotNull()
        assertThat(captureCalls).isEqualTo(0)
        database.openHelper.writableDatabase.execSQL("DROP TRIGGER abort_restore")
        assertThat(importer.importFromJson(payload())).isEqualTo(RestoreOutcome.Complete)
        assertThat(importer.status().first).isNotEqualTo(epoch)
        assertThat(database.transactionDao().getById(11L)?.amountCents).isEqualTo(2000L)
    }

    @Test
    fun malformedPortableRowsNeverReplaceLedgerOrEpoch() = runTest {
        val epoch = seedLive()
        val mutations: List<(JSONObject) -> Unit> = listOf(
            { data -> data.getJSONArray("wallets").put(data.getJSONArray("wallets").getJSONObject(0)) },
            { data -> data.getJSONArray("transactions").getJSONObject(0).put("amountCents", 20.5) },
            { data -> data.getJSONArray("transactions").getJSONObject(0).put("scopeKey", "ACCOUNT:FOREIGN") },
            { data -> data.getJSONArray("transactions").getJSONObject(0)
                .put("isInternalTransfer", true).put("transferGroupId", "missing-other-leg") },
        )
        for (mutate in mutations) {
            val input = JSONObject(payload())
            mutate(input.getJSONObject("data"))
            assertFailsWith<IllegalArgumentException> { importer.importFromJson(input.toString()) }
            assertThat(importer.status()).isEqualTo(epoch to RestorePhase.IDLE)
            assertThat(database.transactionDao().getById(11L)?.amountCents).isEqualTo(1000L)
            assertThat(database.billSplitDao().getCreateReceipt("old-request")).isNotNull()
        }
        assertThat(captureCalls).isEqualTo(0)
        assertThat(platformCalls).isEqualTo(0)
    }

    @Test
    fun journalCiphertextTamperAfterCommitKeepsLedgerAndFenceUntilAuthenticRecovery() = runTest {
        val oldEpoch = seedLive()
        failPlatform = true
        assertThat(importer.importFromJson(payload())).isEqualTo(RestoreOutcome.Pending(RestorePhase.SETTINGS_APPLIED))
        val marker = checkNotNull(database.ledgerControlDao().read())
        val authentic = checkNotNull(marker.settingsPayload)
        assertThat(authentic).startsWith("restore:v1:")
        assertThat(authentic).doesNotContain("restored-category")
        assertThat(authentic).doesNotContain("themeMode")
        assertThat(marker.epoch).isNotEqualTo(oldEpoch)
        val tampered = authentic.replaceRange(20, 21, if (authentic[20] == 'A') "B" else "A")
        database.openHelper.writableDatabase.execSQL(
            "UPDATE ledger_control SET settings_payload=? WHERE id=1", arrayOf(tampered),
        )
        reopen()
        assertThat(importer.resumePending()).isEqualTo(RestoreOutcome.Pending(RestorePhase.SETTINGS_APPLIED, true))
        assertThat(importer.pendingJournalUnavailable()).isTrue()
        assertThat(importer.status()).isEqualTo(marker.epoch to RestorePhase.SETTINGS_APPLIED)
        assertThat(database.transactionDao().getById(11L)?.amountCents).isEqualTo(2000L)
        assertThat(database.billSplitDao().getCreateReceipt("old-request")).isNull()
        assertThat(authority.permit.value).isNull()
        assertThat(captureCalls).isEqualTo(1)
        assertThat(platformCalls).isEqualTo(1)

        // Test-only authoritative copy: prove retry genuinely uses the original
        // authenticated settings, without replaying financial replacement.
        database.openHelper.writableDatabase.execSQL(
            "UPDATE ledger_control SET settings_payload=? WHERE id=1", arrayOf(authentic),
        )
        assertThat(importer.resumePending()).isEqualTo(RestoreOutcome.Complete)
        assertThat(importer.status()).isEqualTo(marker.epoch to RestorePhase.IDLE)
        assertThat(database.ledgerControlDao().read()?.settingsPayload).isNull()
        assertThat(database.transactionDao().getById(11L)?.amountCents).isEqualTo(2000L)
        assertThat(captureCalls).isEqualTo(1)
        assertThat(platformCalls).isEqualTo(2)
    }

    @Test
    fun recoveryJournalRejectsWrongKeyWrongEpochWrongRestoreIdAndPlaintext() = runTest {
        val epoch = UUID.randomUUID().toString()
        val restoreId = UUID.randomUUID().toString()
        val synthetic = """{"customCategories":[{"displayName":"Synthetic private"}]}"""
        val authentic = RestoreSettingsJournal.seal(synthetic, epoch, restoreId, journalCipher)
        assertThat(RestoreSettingsJournal.open(authentic, epoch, restoreId, journalCipher).toString())
            .isEqualTo(JSONObject(synthetic).toString())
        assertFailsWith<RestoreJournalUnreadableException> {
            RestoreSettingsJournal.open(authentic, epoch, restoreId, JvmAesGcmSecretCipher())
        }
        assertFailsWith<RestoreJournalUnreadableException> {
            RestoreSettingsJournal.open(authentic, UUID.randomUUID().toString(), restoreId, journalCipher)
        }
        assertFailsWith<RestoreJournalUnreadableException> {
            RestoreSettingsJournal.open(authentic, epoch, UUID.randomUUID().toString(), journalCipher)
        }
        assertFailsWith<RestoreJournalUnreadableException> {
            RestoreSettingsJournal.open(synthetic, epoch, restoreId, journalCipher)
        }
    }

    private fun openDatabase() {
        database = Room.databaseBuilder(context, NotePayDatabase::class.java, dbName)
            .addCallback(NotePayDatabase.LEDGER_CONTROL_CREATE_CALLBACK).build()
        authority = LedgerAuthority(database, Dispatchers.IO)
        admission = LedgerRestoreAdmission(authority)
        runBlocking {
            val marker = checkNotNull(database.ledgerControlDao().read())
            if (marker.phase == "IDLE") authority.open(authority.beginBoundary())
        }
        importer = DataImporter(database, categories, preferences, context, admission, platform, journalCipher)
        exporter = DataExporter(database, categories, preferences, context, admission)
    }

    private fun reopen() {
        database.close()
        openDatabase()
    }

    private suspend fun seedLive(): String {
        val epoch = importer.status().first
        database.walletDao().upsert(WalletEntity(
            id = 1, name = "Synthetic personal", initialBalanceCents = 0, iconKey = "wallet",
            colorKey = "green", createdAt = 1, scopeKey = "LOCAL",
        ))
        database.transactionDao().upsert(TransactionEntity(
            id = 11, amountCents = 1000, type = "EXPENSE", category = "FOOD", note = "Synthetic",
            occurredAt = 1, walletId = 1, createdAt = 1, scopeKey = "LOCAL",
        ))
        val repo = BillSplitRepositoryImpl(com.notepay.data.local.ScopedBillSplitAccess(database,authority), BillSplitMapper(), database, Dispatchers.IO, authority)
        assertThat(repo.createOnce("old-request", epoch, 11L, listOf("Old" to 100L))).isTrue()
        return epoch
    }

    private fun payload(): String = """
        {
          "version":4,"scopePolicy":"DEVICE_LOCAL_ONLY","data":{
            "wallets":[{"id":1,"name":"Synthetic restored","initialBalanceCents":0,"iconKey":"wallet",
              "colorKey":"green","isActive":true,"createdAt":1}],
            "transactions":[{"id":11,"amountCents":2000,"type":"EXPENSE","category":"FOOD",
              "note":"Synthetic restored","occurredAt":1,"walletId":1,"createdAt":1}],
            "customCategories":[{"id":"restored-category","displayName":"Synthetic category","colorArgb":123,
              "isIncome":false,"iconId":"category_other"}],
            "preferences":{"themeMode":"dark","autoCaptureEnabled":false}
          }
        }
    """.trimIndent()
}
