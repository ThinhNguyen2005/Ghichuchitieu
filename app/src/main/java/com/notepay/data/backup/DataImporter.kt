package com.notepay.data.backup

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import com.notepay.R
import com.notepay.data.local.NotePayDatabase
import kotlinx.coroutines.CancellationException
import com.notepay.data.local.entity.BillSplitEntity
import com.notepay.data.local.entity.DebtEntity
import com.notepay.data.local.entity.DebtPaymentEntity
import com.notepay.data.local.entity.SubscriptionEntity
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import com.notepay.data.repository.CategoryRepositoryImpl
import com.notepay.data.security.BinarySecretCipher
import com.notepay.domain.model.Category
import dagger.hilt.android.qualifiers.ApplicationContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DataImporter @Inject constructor(
    private val database: NotePayDatabase,
    private val categoryRepository: CategoryRepositoryImpl,
    private val preferencesStore: BackupPreferencesStore,
    @param:ApplicationContext private val context: Context,
    private val admission: RestoreAdmission,
    private val platformReconciler: RestorePlatformReconciler,
    private val journalCipher: BinarySecretCipher,
) {
    suspend fun readFileBytes(uri: Uri): ByteArray =
        context.contentResolver.openInputStream(uri)?.use { BackupFileBytes.readBounded(it) }
            ?: throw java.io.IOException(context.getString(R.string.backup_file_read_error))

    suspend fun readFromFile(uri: Uri): String {
        val bytes = readFileBytes(uri)
        return try { BackupFileBytes.parseText(bytes) } finally { bytes.fill(0) }
    }

    /** Returns only durable safe status; never expose journal contents to UI. */
    suspend fun status(): Pair<String, RestorePhase> {
        val state = database.ledgerControlDao().read()
            ?: throw RestoreBlockedException(RestoreBlockReason.STORAGE_UNAVAILABLE)
        if (state.epoch.isBlank()) throw RestoreBlockedException(RestoreBlockReason.STORAGE_UNAVAILABLE)
        val phase = RestorePhase.entries.firstOrNull { it.name == state.phase }
            ?: throw RestoreBlockedException(RestoreBlockReason.STORAGE_UNAVAILABLE)
        if (phase == RestorePhase.IDLE && (state.restoreId != null || state.settingsPayload != null)) {
            throw RestoreBlockedException(RestoreBlockReason.STORAGE_UNAVAILABLE)
        }
        if (phase != RestorePhase.IDLE && (state.restoreId.isNullOrBlank() || state.settingsPayload.isNullOrBlank())) {
            throw RestoreBlockedException(RestoreBlockReason.STORAGE_UNAVAILABLE)
        }
        return state.epoch to phase
    }

    /**
     * Only a v4 local-provenance export may replace an unambiguously local ledger.
     * v1-3 are preserved as preview-only: their format stripped shared ownership.
     * The user-selected input is never deleted/edited. Do not auto-localize it.
     */
    suspend fun importFromJson(jsonString: String): RestoreOutcome {
        require(jsonString.toByteArray(Charsets.UTF_8).size <= BackupFileBytes.MAX_BYTES)
        val root = JSONObject(jsonString)
        val version = BackupFileBytes.requireVersion(root)
        require(version in 1..BACKUP_VERSION)
        val data = root.getJSONObject("data")
        if (version < BACKUP_VERSION) return legacyPreview(version, data)
        require(root.optString("scopePolicy") == BACKUP_LOCAL_SCOPE_POLICY)
        BackupPortableValidator(context).validate(data)
        val categories = parseCustomCategories(data)
        val preferences = if (data.has("preferences")) data.getJSONObject("preferences") else null
        val payload = RestoreSettingsJournal.encode(categories, preferences)

        return admission.restoreExclusive {
            database.withTransaction {
                val control = database.ledgerControlDao()
                val state = control.read()
                    ?: throw RestoreBlockedException(RestoreBlockReason.STORAGE_UNAVAILABLE)
                if (state.phase != RestorePhase.IDLE.name || state.restoreId != null || state.settingsPayload != null) {
                    throw RestoreBlockedException(RestoreBlockReason.RESTORE_PENDING)
                }
                if (state.epoch.isBlank()) throw RestoreBlockedException(RestoreBlockReason.STORAGE_UNAVAILABLE)
                if (control.hasUnsafePortableData()) {
                    throw RestoreBlockedException(RestoreBlockReason.UNSAFE_LOCAL_SCOPE)
                }
                // Validate and acquire the actor fence before entering this transaction.
                // The epoch/marker and replacement commit together or all roll back.
                val restoreId = UUID.randomUUID().toString()
                val epoch = UUID.randomUUID().toString()
                val envelope = RestoreSettingsJournal.seal(payload, epoch, restoreId, journalCipher)
                clearExistingTables()
                insertWallets(data.getJSONArray("wallets"))
                insertTransactions(data.getJSONArray("transactions"))
                if (data.has("billSplits")) insertBillSplits(data.getJSONArray("billSplits"))
                if (data.has("subscriptions")) insertSubscriptions(data.getJSONArray("subscriptions"))
                if (data.has("debts")) insertDebts(data.getJSONArray("debts"))
                if (data.has("debtPayments")) insertDebtPayments(data.getJSONArray("debtPayments"))
                check(control.markLedgerCommitted(state.epoch, epoch, restoreId, envelope) == 1)
            }
            finishPendingLocked()
        }
    }

    suspend fun pendingJournalUnavailable(): Boolean =
        database.ledgerControlDao().read()?.failureCode == "JOURNAL_UNAVAILABLE"

    /** Recovery never reads the original backup again or mutates financial rows. */
    suspend fun resumePending(): RestoreOutcome = admission.restoreExclusive { finishPendingLocked() }

    private suspend fun finishPendingLocked(): RestoreOutcome {
        val control = database.ledgerControlDao()
        val state = control.read() ?: throw RestoreBlockedException(RestoreBlockReason.STORAGE_UNAVAILABLE)
        if (state.epoch.isBlank()) throw RestoreBlockedException(RestoreBlockReason.STORAGE_UNAVAILABLE)
        if (state.phase == RestorePhase.IDLE.name) {
            check(state.restoreId == null && state.settingsPayload == null)
            return RestoreOutcome.NoPending
        }
        val phase = RestorePhase.entries.firstOrNull { it.name == state.phase }
            ?: throw RestoreBlockedException(RestoreBlockReason.STORAGE_UNAVAILABLE)
        val restoreId = state.restoreId ?: throw RestoreBlockedException(RestoreBlockReason.STORAGE_UNAVAILABLE)
        try {
            val journal = RestoreSettingsJournal.open(checkNotNull(state.settingsPayload), state.epoch, restoreId, journalCipher)
            val preferences = journal.optJSONObject("preferences")
            if (phase == RestorePhase.LEDGER_COMMITTED) {
                // All are absolute/idempotent writes. If process death occurs
                // after a write but before phase CAS, repeat this phase only.
                categoryRepository.replaceCustomCategories(parseCustomCategories(journal))
                preferences?.let { preferencesStore.applyDurableRestorePreferences(it) }
                check(control.markSettingsApplied(state.epoch, restoreId) == 1)
            }
            platformReconciler.reconcile(preferences)
            check(control.complete(state.epoch, restoreId) == 1)
            return RestoreOutcome.Complete
        } catch (cancelled: CancellationException) {
            // Durable marker already says the ledger committed; restart can resume.
            throw cancelled
        } catch (error: Exception) {
            // Never include exception messages, backup data or personal identifiers.
            val observed = control.read()
                ?: throw RestoreBlockedException(RestoreBlockReason.STORAGE_UNAVAILABLE)
            if (observed.epoch != state.epoch || observed.restoreId != restoreId) {
                throw RestoreBlockedException(RestoreBlockReason.STORAGE_UNAVAILABLE)
            }
            val pending = RestorePhase.entries.firstOrNull { it.name == observed.phase }
                ?.takeUnless { it == RestorePhase.IDLE }
                ?: throw RestoreBlockedException(RestoreBlockReason.STORAGE_UNAVAILABLE)
            val code = when {
                error is RestoreJournalUnreadableException -> "JOURNAL_UNAVAILABLE"
                pending == RestorePhase.LEDGER_COMMITTED -> "SETTINGS_IO"
                else -> "PLATFORM_RECONCILE"
            }
            // Failure annotation is diagnostic. A write failure must not make an
            // already committed ledger look uncommitted or invite re-import.
            try {
                check(control.recordFailure(state.epoch, restoreId, code) == 1)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The original durable phase remains authoritative.
            }
            return RestoreOutcome.Pending(pending, code == "JOURNAL_UNAVAILABLE")
        }
    }

    private fun legacyPreview(version: Int, data: JSONObject): RestoreOutcome.LegacyPreview {
        fun count(name: String): Int = if (data.has(name)) data.getJSONArray(name).length() else 0
        return RestoreOutcome.LegacyPreview(
            version, data.getJSONArray("wallets").length(), data.getJSONArray("transactions").length(), count("billSplits"),
            count("debts"), count("debtPayments"), count("subscriptions"),
        )
    }

    private suspend fun clearExistingTables() {
        database.debtDao().deleteAllPayments()
        database.debtDao().deleteAllDebts()
        database.billSplitDao().deleteAll()
        database.transactionDao().deleteAll()
        database.subscriptionDao().deleteAll()
        database.walletDao().deleteAll()
    }

    private suspend fun insertWallets(walletsArr: JSONArray) {
        val dao = database.walletDao()
        for (i in 0 until walletsArr.length()) {
            val obj = walletsArr.getJSONObject(i)
            dao.upsert(
                WalletEntity(
                    id = obj.getLong("id"),
                    name = obj.getString("name"),
                    initialBalanceCents = obj.getLong("initialBalanceCents"),
                    iconKey = obj.getString("iconKey"),
                    colorKey = obj.getString("colorKey"),
                    isActive = obj.getBoolean("isActive"),
                    budgetLimitCents = if (obj.isNull("budgetLimitCents")) null else obj.getLong("budgetLimitCents"),
                    linkedPackageName = if (obj.isNull("linkedPackageName")) null else obj.getString("linkedPackageName"),
                    bankBin = if (obj.isNull("bankBin")) null else obj.getString("bankBin"),
                    accountNumber = if (obj.isNull("accountNumber")) null else obj.getString("accountNumber"),
                    accountName = if (obj.isNull("accountName")) null else obj.getString("accountName"),
                    createdAt = obj.getLong("createdAt"),
                    walletType = obj.optString("walletType", "CASH"),
                    accountNature = obj.optString("accountNature", "ASSET"),
                    currencyCode = obj.optString("currencyCode", "VND"),
                    creditLimitCents = if (obj.isNull("creditLimitCents")) null else obj.getLong("creditLimitCents"),
                    isArchived = obj.optBoolean("isArchived", false),
                    purpose = obj.optString("purpose", "PERSONAL"),
                    targetAmountCents = if (obj.isNull("targetAmountCents")) null else obj.getLong("targetAmountCents"),
                    targetDateEpochDay = if (obj.isNull("targetDateEpochDay")) null else obj.getLong("targetDateEpochDay"),
                    includeInTotalBalance = obj.optBoolean("includeInTotalBalance", true),
                    remoteId = null,
                    isShared = false,
                    syncStatus = LOCAL_ONLY_STATUS,
                    sharedRole = null,
                    scopeKey = "LOCAL",
                ),
            )
        }
    }

    private suspend fun insertTransactions(transactionsArr: JSONArray) {
        val dao = database.transactionDao()
        for (i in 0 until transactionsArr.length()) {
            val obj = transactionsArr.getJSONObject(i)
            dao.upsert(
                TransactionEntity(
                    id = obj.getLong("id"),
                    amountCents = obj.getLong("amountCents"),
                    type = obj.getString("type"),
                    category = obj.getString("category"),
                    note = obj.getString("note"),
                    occurredAt = obj.getLong("occurredAt"),
                    walletId = obj.getLong("walletId"),
                    createdAt = obj.getLong("createdAt"),
                    isAutoCapture = obj.optBoolean("isAutoCapture", false),
                    isInternalTransfer = obj.optBoolean("isInternalTransfer", false),
                    transferGroupId = obj.optString("transferGroupId").takeIf { it.isNotBlank() && it != "null" },
                    remoteId = null,
                    operationId = null,
                    syncStatus = LOCAL_ONLY_STATUS,
                    deletedAtEpochMs = null,
                    scopeKey = "LOCAL",
                ),
            )
        }
    }

    private suspend fun insertBillSplits(billSplitsArr: JSONArray) {
        val billSplits = buildList {
            for (i in 0 until billSplitsArr.length()) {
                val obj = billSplitsArr.getJSONObject(i)
                add(
                    BillSplitEntity(
                        id = obj.getLong("id"),
                        transactionId = obj.getLong("transactionId"),
                        debtorName = obj.getString("debtorName"),
                        amountCents = obj.getLong("amountCents"),
                        isPaid = obj.getBoolean("isPaid"),
                        memoCode = obj.getString("memoCode"),
                        paidAt = if (obj.isNull("paidAt")) null else obj.getLong("paidAt"),
                        createdAt = obj.getLong("createdAt"),
                        reconciliationTxId = if (obj.has("reconciliationTxId") && !obj.isNull("reconciliationTxId")) {
                            obj.getLong("reconciliationTxId")
                        } else {
                            null
                        },
                        scopeKey = "LOCAL",
                    ),
                )
            }
        }
        database.billSplitDao().upsertAll(billSplits)
    }

    private suspend fun insertSubscriptions(subscriptionsArr: JSONArray) {
        val dao = database.subscriptionDao()
        for (i in 0 until subscriptionsArr.length()) {
            val obj = subscriptionsArr.getJSONObject(i)
            dao.upsert(
                SubscriptionEntity(
                    id = obj.getLong("id"),
                    name = obj.getString("name"),
                    amountCents = obj.getLong("amountCents"),
                    category = obj.getString("category"),
                    nextDueDate = obj.getLong("nextDueDate"),
                    repeatMonths = obj.getInt("repeatMonths"),
                    remindDaysBefore = obj.getInt("remindDaysBefore"),
                    note = obj.optString("note", ""),
                    isActive = obj.optBoolean("isActive", true),
                    createdAt = obj.getLong("createdAt"),
                ),
            )
        }
    }

    private suspend fun insertDebts(debtsArr: JSONArray) {
        val dao = database.debtDao()
        for (i in 0 until debtsArr.length()) {
            val obj = debtsArr.getJSONObject(i)
            dao.insertDebt(
                DebtEntity(
                    id = obj.getLong("id"),
                    personName = obj.getString("personName"),
                    phoneNumber = if (obj.isNull("phoneNumber")) null else obj.optString("phoneNumber"),
                    type = obj.getString("type"),
                    originalAmountCents = obj.getLong("originalAmountCents"),
                    walletId = if (obj.isNull("walletId")) null else obj.getLong("walletId"),
                    createdAt = obj.getLong("createdAt"),
                    dueDate = if (obj.isNull("dueDate")) null else obj.getLong("dueDate"),
                    note = obj.optString("note", ""),
                    isSettled = obj.optBoolean("isSettled", false),
                    scopeKey = "LOCAL",
                ),
            )
        }
    }

    private suspend fun insertDebtPayments(paymentsArr: JSONArray) {
        val dao = database.debtDao()
        for (i in 0 until paymentsArr.length()) {
            val obj = paymentsArr.getJSONObject(i)
            dao.insertPayment(
                DebtPaymentEntity(
                    id = obj.getLong("id"),
                    debtId = obj.getLong("debtId"),
                    amountCents = obj.getLong("amountCents"),
                    walletId = if (obj.isNull("walletId")) null else obj.getLong("walletId"),
                    paidAt = obj.getLong("paidAt"),
                    note = obj.optString("note", ""),
                    transactionId = if (obj.isNull("transactionId")) null else obj.getLong("transactionId"),
                    scopeKey = "LOCAL",
                ),
            )
        }
    }

    private fun parseCustomCategories(data: JSONObject): List<Category> {
        if (!data.has("customCategories")) return emptyList()

        val categories = buildList {
            val categoryArray = data.getJSONArray("customCategories")
            for (index in 0 until categoryArray.length()) {
                val category = categoryArray.getJSONObject(index)
                add(
                    Category(
                        id = category.getString("id"),
                        displayName = category.getString("displayName"),
                        colorArgb = category.getLong("colorArgb"),
                        isIncome = category.getBoolean("isIncome"),
                        isCustom = true,
                        iconId = category.getString("iconId"),
                    ),
                )
            }
        }
        require(categories.all { it.id.isNotBlank() && it.displayName.isNotBlank() }) {
            context.getString(R.string.backup_invalid_custom_categories)
        }
        require(categories.distinctBy { it.id }.size == categories.size) {
            context.getString(R.string.backup_duplicate_custom_categories)
        }
        return categories
    }

    private companion object {
        const val LOCAL_ONLY_STATUS = "LOCAL_ONLY"
    }
}
