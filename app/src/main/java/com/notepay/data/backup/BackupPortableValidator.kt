package com.notepay.data.backup

import android.content.Context
import com.notepay.R
import com.notepay.domain.model.AccountNature
import com.notepay.domain.model.DebtType
import com.notepay.domain.model.TransactionType
import com.notepay.domain.model.WalletType
import org.json.JSONArray
import org.json.JSONObject

/** One local-portable v4 validator used by both export and import. */
internal class BackupPortableValidator(private val context: Context) {
    fun validate(data: JSONObject) {
        requireNoOwnerMetadata(data)
        requireUniquePositiveIds(data)
        validateBackupData(data)
    }

    // Never accept lossy Double/String coercion for financial IDs or amounts.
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

    private fun requireNoOwnerMetadata(data: JSONObject) {
        val forbidden = setOf(
            "remoteId", "remote_id", "isShared", "is_shared", "scopeKey", "scope_key",
            "sharedRole", "shared_role", "syncStatus", "sync_status", "operationId", "operation_id",
            "createdByUserId", "created_by_user_id", "createdByName", "created_by_name",
            "deletedAtEpochMs", "deleted_at_epoch_ms",
        )
        for (name in listOf("wallets", "transactions", "billSplits", "debts", "debtPayments")) {
            if (!data.has(name)) continue
            val rows = data.getJSONArray(name)
            for (index in 0 until rows.length()) {
                val row = rows.getJSONObject(index)
                require(forbidden.none(row::has))
            }
        }
        require(!data.has("syncOutbox") && !data.has("sync_outbox"))
    }

    private fun validateBackupData(data: JSONObject) {
        val walletIds = validateWallets(data.getJSONArray("wallets"))
        val transactionIds = validateTransactions(data.getJSONArray("transactions"), walletIds)
        validateTransfers(data)
        if (data.has("billSplits")) {
            validateBillSplits(data.getJSONArray("billSplits"), transactionIds)
            validateReconciliationLinks(data)
        }
        if (data.has("subscriptions")) validateSubscriptions(data.getJSONArray("subscriptions"))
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
            val id = wallet.strictLong("id")
            require(id >= 0L) { context.getString(R.string.backup_invalid_wallet) }
            require(wallet.getString("name").isNotBlank()) { context.getString(R.string.backup_empty_wallet_name) }
            if (wallet.has("walletType")) WalletType.valueOf(wallet.getString("walletType"))
            if (wallet.has("accountNature")) AccountNature.valueOf(wallet.getString("accountNature"))
            wallet.strictLong("initialBalanceCents")
            wallet.getString("iconKey")
            wallet.getString("colorKey")
            wallet.getBoolean("isActive")
            wallet.strictLong("createdAt")
            for (field in listOf("budgetLimitCents", "creditLimitCents", "targetAmountCents", "targetDateEpochDay")) {
                if (!wallet.isNull(field)) wallet.strictLong(field)
            }
            add(id)
        }
    }

    private fun validateTransactions(transactions: JSONArray, walletIds: Set<Long>): Set<Long> = buildSet {
        for (index in 0 until transactions.length()) {
            val transaction = transactions.getJSONObject(index)
            val id = transaction.strictLong("id")
            require(id >= 0L) { context.getString(R.string.backup_invalid_transaction) }
            require(transaction.strictLong("amountCents") >= 0L) { context.getString(R.string.backup_invalid_amount) }
            val typeStr = transaction.getString("type")
            require(typeStr.isNotBlank()) { context.getString(R.string.backup_invalid_type) }
            TransactionType.valueOf(typeStr)
            require(transaction.getString("category").isNotBlank()) { context.getString(R.string.backup_invalid_category) }
            transaction.getString("note")
            transaction.strictLong("occurredAt")
            val walletId = transaction.strictLong("walletId")
            require(walletId in walletIds) { context.getString(R.string.backup_invalid_transaction) }
            transaction.strictLong("createdAt")
            add(id)
        }
    }

    private fun validateBillSplits(billSplits: JSONArray, transactionIds: Set<Long>) {
        for (index in 0 until billSplits.length()) {
            val split = billSplits.getJSONObject(index)
            require(split.strictLong("amountCents") > 0L) { context.getString(R.string.backup_invalid_amount) }
            split.getString("debtorName")
            split.getString("memoCode")
            split.getBoolean("isPaid")
            split.strictLong("createdAt")
            if (!split.isNull("paidAt")) split.strictLong("paidAt")
            require(split.strictLong("transactionId") in transactionIds) {
                context.getString(R.string.backup_invalid_transaction)
            }
            if (split.has("reconciliationTxId") && !split.isNull("reconciliationTxId")) {
                require(split.strictLong("reconciliationTxId") in transactionIds) {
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
        val splitIds = (0 until splits.length()).map { splits.getJSONObject(it).strictLong("id") }
        require(splitIds.distinct().size == splitIds.size) { context.getString(R.string.backup_invalid_transaction) }
        val transactions = data.getJSONArray("transactions")
        val txById = (0 until transactions.length()).map(transactions::getJSONObject).associateBy { it.strictLong("id") }
        val wallets = data.getJSONArray("wallets")
        val currencyById = (0 until wallets.length()).map(wallets::getJSONObject)
            .associate { it.strictLong("id") to it.optString("currencyCode", "VND") }
        require(txById.size == transactions.length() && currencyById.size == wallets.length()) {
            context.getString(R.string.backup_invalid_transaction)
        }

        for ((incomeId, group) in linked.groupBy { it.strictLong("reconciliationTxId") }) {
            val income = requireNotNull(txById[incomeId])
            val incomeCurrency = currencyById[income.strictLong("walletId")]
            require(isNonTransferType(income, TransactionType.INCOME)) { context.getString(R.string.backup_invalid_transaction) }
            var total = 0L
            for (split in group) {
                val parent = requireNotNull(txById[split.strictLong("transactionId")])
                require(split.getBoolean("isPaid") && !split.isNull("paidAt")) {
                    context.getString(R.string.backup_invalid_transaction)
                }
                require(isNonTransferType(parent, TransactionType.EXPENSE) &&
                    incomeCurrency == currencyById[parent.strictLong("walletId")]
                ) { context.getString(R.string.backup_invalid_transaction) }
                total = Math.addExact(total, split.strictLong("amountCents"))
            }
            require(total == income.strictLong("amountCents")) { context.getString(R.string.backup_invalid_amount) }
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
            val id = debt.strictLong("id")
            DebtType.valueOf(debt.getString("type"))
            require(debt.getString("personName").isNotBlank()) { context.getString(R.string.backup_invalid_transaction) }
            require(debt.strictLong("originalAmountCents") > 0L) { context.getString(R.string.backup_invalid_amount) }
            debt.strictLong("createdAt")
            if (!debt.isNull("dueDate")) debt.strictLong("dueDate")
            val walletId = if (debt.isNull("walletId")) null else debt.strictLong("walletId")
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
            require(payment.strictLong("debtId") in debtIds) { context.getString(R.string.backup_invalid_transaction) }
            require(payment.strictLong("amountCents") > 0L) { context.getString(R.string.backup_invalid_amount) }
            payment.strictLong("paidAt")
            val txId = if (payment.isNull("transactionId")) null else payment.strictLong("transactionId")
            require(txId == null || txId in transactionIds) { context.getString(R.string.backup_invalid_transaction) }
            val walletId = if (payment.isNull("walletId")) null else payment.strictLong("walletId")
            require(walletId == null || walletId in walletIds) { context.getString(R.string.backup_invalid_wallet) }
        }
    }


    /** New and existing local backups must obey the same linked-payment economics as Room writes.
     * Unknown/invalid legacy relations are refused, never detached or repaired implicitly. */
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

    private fun validateSubscriptions(rows: JSONArray) {
        for (index in 0 until rows.length()) {
            val row = rows.getJSONObject(index)
            require(row.getString("name").isNotBlank())
            require(row.strictLong("amountCents") >= 0L)
            row.getString("category")
            row.strictLong("nextDueDate")
            require(row.strictLong("repeatMonths") in 1L..Int.MAX_VALUE.toLong())
            require(row.strictLong("remindDaysBefore") in 0L..Int.MAX_VALUE.toLong())
            row.strictLong("createdAt")
        }
    }

    private fun validateTransfers(data: JSONObject) {
        val wallets = data.getJSONArray("wallets")
        val currency = (0 until wallets.length()).map(wallets::getJSONObject)
            .associate { it.strictLong("id") to it.optString("currencyCode", "VND") }
        val rows = data.getJSONArray("transactions")
        val groups = (0 until rows.length()).map(rows::getJSONObject)
            .filter { !it.isNull("transferGroupId") }
            .groupBy { it.getString("transferGroupId") }
        // Existing older personal rows may have an internal flag without a group.
        // Preserve that flag without inventing a missing pair or ownership.
        for ((groupId, members) in groups) {
            require(groupId.isNotBlank() && members.size == 2)
            val outgoing = requireNotNull(members.singleOrNull { it.getString("type") == "EXPENSE" })
            val incoming = requireNotNull(members.singleOrNull { it.getString("type") == "INCOME" })
            require(members.all { it.optBoolean("isInternalTransfer", false) })
            val fromWallet = outgoing.strictLong("walletId")
            val toWallet = incoming.strictLong("walletId")
            require(fromWallet != toWallet)
            val outgoingAmount = outgoing.strictLong("amountCents")
            val incomingAmount = incoming.strictLong("amountCents")
            require(outgoingAmount > 0L && incomingAmount > 0L)
            if (currency[fromWallet] == currency[toWallet]) require(outgoingAmount == incomingAmount)
        }
    }
}
