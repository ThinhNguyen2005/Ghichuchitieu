package com.notepay.data.backup

import android.content.Context
import android.net.Uri
import com.notepay.R
import com.notepay.data.datastore.AppSettingsDataStore
import com.notepay.data.datastore.BudgetSettings
import com.notepay.data.datastore.BudgetSettingsStore
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.entity.BillSplitEntity
import com.notepay.data.local.entity.DebtEntity
import com.notepay.data.local.entity.DebtPaymentEntity
import com.notepay.data.local.entity.SubscriptionEntity
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import com.notepay.data.repository.CategoryRepositoryImpl
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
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
    private val budgetSettingsStore: BudgetSettingsStore,
    private val appSettingsDataStore: AppSettingsDataStore,
    @param:ApplicationContext private val context: Context,
) {
    suspend fun exportToJson(): String {
        val wallets = database.walletDao().getAll()
        val transactions = database.transactionDao().getAll()
        val billSplits = database.billSplitDao().getAll()
        val subscriptions = database.subscriptionDao().getAll()
        val debts = database.debtDao().getAllDebts()
        val debtPayments = database.debtDao().getAllPayments()
        val categories = categoryRepository.getCategories().filter { it.isCustom }

        val themeColor = try {
            appSettingsDataStore.themeColor.first()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            "green"
        }

        val habitsPrefs = context.getSharedPreferences("notepay_category_habits", Context.MODE_PRIVATE)
        val habits = buildMap {
            for ((k, v) in habitsPrefs.all) {
                if (v is Int) put(k, v)
            }
        }

        val budgetSettings = try {
            budgetSettingsStore.settings.first()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            BudgetSettings()
        }

        val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val backup = BackupPackage(
            exportedAt = dateFormat.format(Date()),
            data = BackupData(
                wallets = wallets,
                transactions = transactions,
                billSplits = billSplits,
                subscriptions = subscriptions,
                debts = debts,
                debtPayments = debtPayments,
                customCategories = categories.map {
                    CustomCategoryDto(it.id, it.displayName, it.colorArgb, it.iconId, it.isIncome)
                },
                preferences = BackupPreferences(
                    themeColor = themeColor,
                    themeCustomColor = "#1B7F4F",
                    monthlyBudgetCents = budgetSettings.monthlyBudgetCents,
                    categoryHabits = habits,
                ),
            ),
        )
        return backupToJson(backup)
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
            put("preferences", serializePreferences(backup.data.preferences))
        }
        return JSONObject().apply {
            put("version", backup.version)
            put("exportedAt", backup.exportedAt)
            put("data", data)
        }.toString(2)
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

    private fun serializeBillSplits(billSplits: List<BillSplitEntity>): JSONArray = JSONArray().apply {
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

    private fun serializePreferences(preferences: BackupPreferences): JSONObject = JSONObject().apply {
        put("themeColor", preferences.themeColor)
        put("themeCustomColor", preferences.themeCustomColor)
        put("monthlyBudgetCents", preferences.monthlyBudgetCents)
        val habitsObj = JSONObject()
        for ((k, v) in preferences.categoryHabits) {
            habitsObj.put(k, v)
        }
        put("categoryHabits", habitsObj)
    }
}
