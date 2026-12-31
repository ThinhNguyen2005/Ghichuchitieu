package com.notepay.data.backup

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import com.notepay.R
import com.notepay.core.platform.widget.WidgetUpdateHelper
import com.notepay.data.local.NotePayDatabase
import kotlinx.coroutines.CancellationException
import com.notepay.data.local.entity.BillSplitEntity
import com.notepay.data.local.entity.DebtEntity
import com.notepay.data.local.entity.DebtPaymentEntity
import com.notepay.data.local.entity.SubscriptionEntity
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import com.notepay.data.repository.CategoryRepositoryImpl
import com.notepay.domain.model.AccountNature
import com.notepay.domain.model.Category
import com.notepay.domain.model.DebtType
import com.notepay.domain.model.TransactionType
import com.notepay.domain.model.WalletType
import dagger.hilt.android.qualifiers.ApplicationContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DataImporter @Inject constructor(
    private val database: NotePayDatabase,
    private val categoryRepository: CategoryRepositoryImpl,
    private val preferencesStore: BackupPreferencesStore,
    @param:ApplicationContext private val context: Context,
) {
    suspend fun readFromFile(uri: Uri): String {
        return context.contentResolver.openInputStream(uri)?.use { stream ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var totalBytes = 0
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                totalBytes += count
                require(totalBytes <= MAX_BACKUP_BYTES) { context.getString(R.string.backup_size_limit) }
                output.write(buffer, 0, count)
            }
            output.toString(Charsets.UTF_8.name())
        } ?: throw java.io.IOException(context.getString(R.string.backup_file_read_error))
    }

    /**
     * Import dữ liệu từ JSON. Các bảng Room được xóa và nhập trong cùng một transaction.
     * Phải chạy trên IO dispatcher.
     */
    suspend fun importFromJson(jsonString: String) {
        val root = JSONObject(jsonString)
        val version = root.optInt("version", 0)
        require(version in 1..BACKUP_VERSION) { context.getString(R.string.backup_version_incompatible, version) }

        val data = root.getJSONObject("data")
        requireUniquePositiveIds(data)
        validateBackupData(data)
        val customCategories = parseCustomCategories(data)

        database.withTransaction {
            clearExistingTables()
            insertWallets(data.getJSONArray("wallets"))
            insertTransactions(data.getJSONArray("transactions"))
            if (data.has("billSplits")) insertBillSplits(data.getJSONArray("billSplits"))
            if (data.has("subscriptions")) insertSubscriptions(data.getJSONArray("subscriptions"))
            if (data.has("debts")) insertDebts(data.getJSONArray("debts"))
            if (data.has("debtPayments")) insertDebtPayments(data.getJSONArray("debtPayments"))
        }

        categoryRepository.replaceCustomCategories(customCategories)

        if (data.has("preferences")) {
            preferencesStore.importPreferences(data.getJSONObject("preferences"))
        }

        try {
            WidgetUpdateHelper.notifyWidgetsDataChanged(context)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Backup import succeeded; ignore widget refresh issues in unit tests or headless runs.
        }
    }

    private suspend fun clearExistingTables() {
        database.syncOutboxDao().deleteAll()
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
                ),
            )
        }
    }

    private fun JSONObject.strictLong(key: String): Long = when (val value = get(key)) {
        is Int -> value.toLong()
        is Long -> value
        else -> throw IllegalArgumentException("Invalid integer in backup")
    }

    private fun requireUniquePositiveIds(data: JSONObject) {
        for (name in listOf("wallets", "transactions", "billSplits", "debts", "debtPayments", "subscriptions")) {
            if (!data.has(name)) continue
            val rows = data.getJSONArray(name)
            val ids = hashSetOf<Long>()
            for (index in 0 until rows.length()) {
                val id = rows.getJSONObject(index).strictLong("id")
                require(id > 0 && ids.add(id))
            }
        }
    }

    private fun validateDebtPaymentLinks(data: JSONObject) {
        val payments = data.getJSONArray("debtPayments")
        if (payments.length() == 0) return
        val debts = data.getJSONArray("debts")
        val transactions = data.getJSONArray("transactions")
        val wallets = data.getJSONArray("wallets")
        val debtById = (0 until debts.length()).map(debts::getJSONObject).associateBy { it.strictLong("id") }
        val txById = (0 until transactions.length()).map(transactions::getJSONObject).associateBy { it.strictLong("id") }
        val currencies = (0 until wallets.length()).map(wallets::getJSONObject)
            .associate { it.strictLong("id") to it.optString("currencyCode", "VND") }
        val splits = data.optJSONArray("billSplits") ?: JSONArray()
        val reserved = buildSet {
            for (index in 0 until splits.length()) {
                val split = splits.getJSONObject(index)
                add(split.strictLong("transactionId"))
                if (!split.isNull("reconciliationTxId")) add(split.strictLong("reconciliationTxId"))
            }
        }.toMutableSet()
        for (index in 0 until payments.length()) {
            val payment = payments.getJSONObject(index)
            val debt = requireNotNull(debtById[payment.strictLong("debtId")])
            val debtCurrency = if (debt.isNull("walletId")) "VND" else currencies[debt.strictLong("walletId")]
            if (!payment.isNull("walletId")) require(currencies[payment.strictLong("walletId")] == debtCurrency)
            if (!payment.isNull("transactionId")) {
                val txId = payment.strictLong("transactionId")
                require(reserved.add(txId)) { context.getString(R.string.backup_invalid_transaction) }
                validateDebtPaymentTransaction(payment, debt, requireNotNull(txById[txId]))
            }
        }
    }

    private fun validateDebtPaymentTransaction(payment: JSONObject, debt: JSONObject, tx: JSONObject) {
        val type = when (DebtType.valueOf(debt.getString("type"))) {
            DebtType.LEND -> TransactionType.INCOME
            DebtType.BORROW -> TransactionType.EXPENSE
        }
        require(!payment.isNull("walletId") && payment.strictLong("walletId") == tx.strictLong("walletId"))
        require(isNonTransferType(tx, type) && tx.isNull("transferGroupId"))
        require(tx.strictLong("amountCents") == payment.strictLong("amountCents")) {
            context.getString(R.string.backup_invalid_amount)
        }
    }

    private fun validateBackupData(data: JSONObject) {
        val walletIds = validateWallets(data.getJSONArray("wallets"))
        val transactionIds = validateTransactions(data.getJSONArray("transactions"), walletIds)
        if (data.has("billSplits")) {
            validateBillSplits(data.getJSONArray("billSplits"), transactionIds)
            validateReconciliationLinks(data)
        }
        if (data.has("subscriptions")) data.getJSONArray("subscriptions")
        val debtIds = if (data.has("debts")) validateDebts(data.getJSONArray("debts"), walletIds) else emptySet()
        if (data.has("debtPayments")) {
            validateDebtPayments(data.getJSONArray("debtPayments"), debtIds, transactionIds, walletIds)
            validateDebtPaymentLinks(data)
        }
        if (data.has("customCategories")) data.getJSONArray("customCategories")
        if (data.has("preferences")) data.getJSONObject("preferences")
    }

    private fun validateWallets(wallets: JSONArray): Set<Long> = buildSet {
        for (index in 0 until wallets.length()) {
            val wallet = wallets.getJSONObject(index)
            val id = wallet.getLong("id")
            require(id >= 0L) { context.getString(R.string.backup_invalid_wallet) }
            require(wallet.getString("name").isNotBlank()) { context.getString(R.string.backup_empty_wallet_name) }
            if (wallet.has("walletType")) WalletType.valueOf(wallet.getString("walletType"))
            if (wallet.has("accountNature")) AccountNature.valueOf(wallet.getString("accountNature"))
            wallet.getLong("initialBalanceCents")
            wallet.getString("iconKey")
            wallet.getString("colorKey")
            wallet.getBoolean("isActive")
            wallet.getLong("createdAt")
            add(id)
        }
    }

    private fun validateTransactions(transactions: JSONArray, walletIds: Set<Long>): Set<Long> = buildSet {
        for (index in 0 until transactions.length()) {
            val transaction = transactions.getJSONObject(index)
            val id = transaction.getLong("id")
            require(id >= 0L) { context.getString(R.string.backup_invalid_transaction) }
            require(transaction.getLong("amountCents") >= 0L) { context.getString(R.string.backup_invalid_amount) }
            val typeStr = transaction.getString("type")
            require(typeStr.isNotBlank()) { context.getString(R.string.backup_invalid_type) }
            TransactionType.valueOf(typeStr)
            require(transaction.getString("category").isNotBlank()) { context.getString(R.string.backup_invalid_category) }
            transaction.getString("note")
            transaction.getLong("occurredAt")
            val walletId = transaction.getLong("walletId")
            require(walletId in walletIds) { context.getString(R.string.backup_invalid_transaction) }
            transaction.getLong("createdAt")
            add(id)
        }
    }

    private fun validateBillSplits(billSplits: JSONArray, transactionIds: Set<Long>) {
        for (index in 0 until billSplits.length()) {
            val split = billSplits.getJSONObject(index)
            require(split.getLong("amountCents") > 0L) { context.getString(R.string.backup_invalid_amount) }
            require(split.getLong("transactionId") in transactionIds) {
                context.getString(R.string.backup_invalid_transaction)
            }
            if (split.has("reconciliationTxId") && !split.isNull("reconciliationTxId")) {
                require(split.getLong("reconciliationTxId") in transactionIds) {
                    context.getString(R.string.backup_invalid_transaction)
                }
            }
        }
    }

    // Legacy backups without reconciliation links remain valid. Validate linked records before
    // replacing local data; imported wallets/transactions are deliberately detached from cloud.
    private fun validateReconciliationLinks(data: JSONObject) {
        val splits = data.getJSONArray("billSplits")
        val linked = (0 until splits.length()).map(splits::getJSONObject)
            .filter { !it.isNull("reconciliationTxId") }
        if (linked.isEmpty()) return
        val splitIds = (0 until splits.length()).map { splits.getJSONObject(it).getLong("id") }
        require(splitIds.distinct().size == splitIds.size) { context.getString(R.string.backup_invalid_transaction) }
        val transactions = data.getJSONArray("transactions")
        val txById = (0 until transactions.length()).map(transactions::getJSONObject).associateBy { it.getLong("id") }
        val wallets = data.getJSONArray("wallets")
        val currencyById = (0 until wallets.length()).map(wallets::getJSONObject)
            .associate { it.getLong("id") to it.optString("currencyCode", "VND") }
        require(txById.size == transactions.length() && currencyById.size == wallets.length()) {
            context.getString(R.string.backup_invalid_transaction)
        }

        for ((incomeId, group) in linked.groupBy { it.getLong("reconciliationTxId") }) {
            val income = requireNotNull(txById[incomeId])
            val incomeCurrency = currencyById[income.getLong("walletId")]
            require(isNonTransferType(income, TransactionType.INCOME)) { context.getString(R.string.backup_invalid_transaction) }
            var total = 0L
            for (split in group) {
                val parent = requireNotNull(txById[split.getLong("transactionId")])
                require(split.getBoolean("isPaid") && !split.isNull("paidAt")) {
                    context.getString(R.string.backup_invalid_transaction)
                }
                require(isNonTransferType(parent, TransactionType.EXPENSE) &&
                    incomeCurrency == currencyById[parent.getLong("walletId")]
                ) { context.getString(R.string.backup_invalid_transaction) }
                total = Math.addExact(total, split.getLong("amountCents"))
            }
            require(total == income.getLong("amountCents")) { context.getString(R.string.backup_invalid_amount) }
        }
    }

    private fun isNonTransferType(transaction: JSONObject, type: TransactionType): Boolean {
        val hasGroup = !transaction.isNull("transferGroupId") &&
            transaction.optString("transferGroupId").isNotBlank()
        return transaction.getString("type") == type.name && !transaction.optBoolean("isInternalTransfer", false) && !hasGroup
    }

    private fun validateDebts(debts: JSONArray, walletIds: Set<Long>): Set<Long> = buildSet {
        for (index in 0 until debts.length()) {
            val debt = debts.getJSONObject(index)
            val id = debt.getLong("id")
            DebtType.valueOf(debt.getString("type"))
            require(debt.getString("personName").isNotBlank()) { context.getString(R.string.backup_invalid_transaction) }
            require(debt.getLong("originalAmountCents") > 0L) { context.getString(R.string.backup_invalid_amount) }
            val walletId = if (debt.isNull("walletId")) null else debt.getLong("walletId")
            require(walletId == null || walletId in walletIds) { context.getString(R.string.backup_invalid_wallet) }
            add(id)
        }
    }

    private fun validateDebtPayments(
        payments: JSONArray,
        debtIds: Set<Long>,
        transactionIds: Set<Long>,
        walletIds: Set<Long>,
    ) {
        for (index in 0 until payments.length()) {
            val payment = payments.getJSONObject(index)
            require(payment.getLong("debtId") in debtIds) { context.getString(R.string.backup_invalid_transaction) }
            require(payment.getLong("amountCents") > 0L) { context.getString(R.string.backup_invalid_amount) }
            val txId = if (payment.isNull("transactionId")) null else payment.getLong("transactionId")
            require(txId == null || txId in transactionIds) { context.getString(R.string.backup_invalid_transaction) }
            val walletId = if (payment.isNull("walletId")) null else payment.getLong("walletId")
            require(walletId == null || walletId in walletIds) { context.getString(R.string.backup_invalid_wallet) }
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
        const val MAX_BACKUP_BYTES = 20 * 1024 * 1024
        const val LOCAL_ONLY_STATUS = "LOCAL_ONLY"
    }
}
