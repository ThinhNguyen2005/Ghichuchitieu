package com.notepay.data.backup

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import com.notepay.R
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.entity.BillSplitEntity
import com.notepay.data.local.entity.DebtEntity
import com.notepay.data.local.entity.DebtPaymentEntity
import com.notepay.data.local.entity.SubscriptionEntity
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import com.notepay.data.repository.CategoryRepositoryImpl
import dagger.hilt.android.qualifiers.ApplicationContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DataExporter @Inject constructor(
    private val database: NotePayDatabase,
    private val categoryRepository: CategoryRepositoryImpl,
    private val preferencesStore: BackupPreferencesStore,
    @param:ApplicationContext private val context: Context,
    private val admission: RestoreAdmission,
) {
    suspend fun exportToJson(): String {
        // Metadata-only preflight gives a typed recovery blocker even when the
        // durable marker intentionally keeps admission closed. No financial
        // query runs before the exclusive snapshot gate.
        assertPortableMarker()
        return admission.localPortableRead { exportSnapshot() }
    }

    private suspend fun exportSnapshot(): String {
        database.withTransaction { assertPortableSource() }
        // SharedPreferences/DataStore are separate stores and cannot participate
        // in the Room transaction. Gather them outside its lock.
        val categories = categoryRepository.getCategories().filter { it.isCustom }
        val preferences = preferencesStore.exportPreferences()

        // All six relational tables must describe the same committed snapshot.
        // Serialize after the transaction so JSON formatting does not hold the lock.
        val data = database.withTransaction {
            assertPortableSource()
            BackupData(
                wallets = database.walletDao().getAll(),
                transactions = database.transactionDao().getAll(),
                billSplits = database.billSplitDao().getAll(),
                subscriptions = database.subscriptionDao().getAll(),
                debts = database.debtDao().getAllDebts(),
                debtPayments = database.debtDao().getAllPayments(),
                customCategories = categories.map {
                    CustomCategoryDto(it.id, it.displayName, it.colorArgb, it.iconId, it.isIncome)
                },
                preferences = preferences,
            )
        }
        val exportedTxIds = data.transactions.map { it.id }.toSet()
        // Portable exports exclude soft-deleted transactions. Required finance
        // relationships must never silently point outside the exported snapshot.
        check(data.billSplits.all { it.transactionId in exportedTxIds &&
            (it.reconciliationTxId == null || it.reconciliationTxId in exportedTxIds) } &&
            data.debtPayments.all { it.transactionId == null || it.transactionId in exportedTxIds }
        ) { context.getString(R.string.backup_snapshot_link_missing) }

        val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        // Ensure a backup produced here can fit the same bounded restore journal.
        RestoreSettingsJournal.encode(categories, preferencesStore.serializePreferences(preferences))
        return backupToJson(BackupPackage(exportedAt = dateFormat.format(Date()), data = data))
    }

    private suspend fun assertPortableMarker() {
        val state = database.ledgerControlDao().read().requireKnownRestoreControl()
        if (!state.isIdleRestoreMarker()) throw RestoreBlockedException(RestoreBlockReason.RESTORE_PENDING)
    }

    private suspend fun assertPortableSource() {
        // Revalidate marker and scope inside the exclusive Room snapshot.
        assertPortableMarker()
        if (database.ledgerControlDao().hasUnsafePortableData()) {
            throw RestoreBlockedException(RestoreBlockReason.UNSAFE_LOCAL_SCOPE)
        }
    }

    suspend fun readFromFile(uri: Uri): String {
        return context.contentResolver.openInputStream(uri)?.use { stream ->
            BufferedReader(InputStreamReader(stream)).readText()
        } ?: throw java.io.IOException(context.getString(R.string.backup_file_read_error))
    }

    private fun backupToJson(backup: BackupPackage): String {
        val data = JSONObject().apply {
            put("wallets", serializeWallets(backup.data.wallets))
            put("transactions", serializeTransactions(backup.data.transactions))
            put("billSplits", serializeBillSplits(backup.data.billSplits))
            put("subscriptions", serializeSubscriptions(backup.data.subscriptions))
            put("debts", serializeDebts(backup.data.debts))
            put("debtPayments", serializeDebtPayments(backup.data.debtPayments))
            put("customCategories", serializeCategories(backup.data.customCategories))
            put("preferences", preferencesStore.serializePreferences(backup.data.preferences))
        }
        BackupPortableValidator(context).validate(data)
        return JSONObject().apply {
            put("version", backup.version)
            put("scopePolicy", BACKUP_LOCAL_SCOPE_POLICY)
            put("exportedAt", backup.exportedAt)
            put("data", data)
        }.toString(2).also { require(it.toByteArray(Charsets.UTF_8).size <= BackupFileBytes.MAX_BYTES) }
    }

    private fun serializeWallets(wallets: List<WalletEntity>): JSONArray = JSONArray().apply {
        wallets.forEach { w ->
            put(JSONObject().apply {
                put("id", w.id)
                put("name", w.name)
                put("initialBalanceCents", w.initialBalanceCents)
                put("iconKey", w.iconKey)
                put("colorKey", w.colorKey)
                put("isActive", w.isActive)
                put("budgetLimitCents", w.budgetLimitCents ?: JSONObject.NULL)
                put("linkedPackageName", w.linkedPackageName ?: JSONObject.NULL)
                put("bankBin", w.bankBin ?: JSONObject.NULL)
                put("accountNumber", w.accountNumber ?: JSONObject.NULL)
                put("accountName", w.accountName ?: JSONObject.NULL)
                put("createdAt", w.createdAt)
                put("walletType", w.walletType)
                put("accountNature", w.accountNature)
                put("currencyCode", w.currencyCode)
                put("creditLimitCents", w.creditLimitCents ?: JSONObject.NULL)
                put("isArchived", w.isArchived)
                put("purpose", w.purpose)
                put("targetAmountCents", w.targetAmountCents ?: JSONObject.NULL)
                put("targetDateEpochDay", w.targetDateEpochDay ?: JSONObject.NULL)
                put("includeInTotalBalance", w.includeInTotalBalance)
            })
        }
    }

    private fun serializeTransactions(transactions: List<TransactionEntity>): JSONArray = JSONArray().apply {
        transactions.forEach { t ->
            put(JSONObject().apply {
                put("id", t.id)
                put("amountCents", t.amountCents)
                put("type", t.type)
                put("category", t.category)
                put("note", t.note)
                put("occurredAt", t.occurredAt)
                put("walletId", t.walletId)
                put("createdAt", t.createdAt)
                put("isAutoCapture", t.isAutoCapture)
                put("isInternalTransfer", t.isInternalTransfer)
                put("transferGroupId", t.transferGroupId ?: JSONObject.NULL)
            })
        }
    }

    private fun serializeBillSplits(
        billSplits: List<BillSplitEntity>,
    ): JSONArray = JSONArray().apply {
        billSplits.forEach { b ->
            put(JSONObject().apply {
                put("id", b.id)
                put("transactionId", b.transactionId)
                put("debtorName", b.debtorName)
                put("amountCents", b.amountCents)
                put("isPaid", b.isPaid)
                put("memoCode", b.memoCode)
                put("paidAt", b.paidAt ?: JSONObject.NULL)
                put("createdAt", b.createdAt)
                put("reconciliationTxId", b.reconciliationTxId ?: JSONObject.NULL)
            })
        }
    }

    private fun serializeSubscriptions(subscriptions: List<SubscriptionEntity>): JSONArray = JSONArray().apply {
        subscriptions.forEach { s ->
            put(JSONObject().apply {
                put("id", s.id)
                put("name", s.name)
                put("amountCents", s.amountCents)
                put("category", s.category)
                put("nextDueDate", s.nextDueDate)
                put("repeatMonths", s.repeatMonths)
                put("remindDaysBefore", s.remindDaysBefore)
                put("note", s.note)
                put("isActive", s.isActive)
                put("createdAt", s.createdAt)
            })
        }
    }

    private fun serializeDebts(debts: List<DebtEntity>): JSONArray = JSONArray().apply {
        debts.forEach { d ->
            put(JSONObject().apply {
                put("id", d.id)
                put("personName", d.personName)
                put("phoneNumber", d.phoneNumber ?: JSONObject.NULL)
                put("type", d.type)
                put("originalAmountCents", d.originalAmountCents)
                put("walletId", d.walletId ?: JSONObject.NULL)
                put("createdAt", d.createdAt)
                put("dueDate", d.dueDate ?: JSONObject.NULL)
                put("note", d.note)
                put("isSettled", d.isSettled)
            })
        }
    }

    private fun serializeDebtPayments(payments: List<DebtPaymentEntity>): JSONArray = JSONArray().apply {
        payments.forEach { p ->
            put(JSONObject().apply {
                put("id", p.id)
                put("debtId", p.debtId)
                put("amountCents", p.amountCents)
                put("walletId", p.walletId ?: JSONObject.NULL)
                put("paidAt", p.paidAt)
                put("note", p.note)
                put("transactionId", p.transactionId ?: JSONObject.NULL)
            })
        }
    }

    private fun serializeCategories(categories: List<CustomCategoryDto>): JSONArray = JSONArray().apply {
        categories.forEach { c ->
            put(JSONObject().apply {
                put("id", c.id)
                put("displayName", c.displayName)
                put("colorArgb", c.colorArgb)
                put("iconId", c.iconId)
                put("isIncome", c.isIncome)
            })
        }
    }
}
