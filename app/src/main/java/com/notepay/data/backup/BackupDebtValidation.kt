package com.notepay.data.backup

import android.content.Context
import com.notepay.R
import com.notepay.domain.model.DebtType
import com.notepay.domain.model.TransactionType
import org.json.JSONArray
import org.json.JSONObject

internal fun validateBackupDebts(data: JSONObject, walletIds: Set<Long>, context: Context) {
    if (data.has("debts")) validateDebts(data.getJSONArray("debts"), walletIds, context)
    if (data.has("debtPayments")) validateDebtPayments(data, context)
}

private fun validateDebts(debts: JSONArray, walletIds: Set<Long>, context: Context) {
    for (index in 0 until debts.length()) {
        val debt = debts.getJSONObject(index)
        DebtType.valueOf(debt.getString("type"))
        require(debt.getString("personName").isNotBlank()) { context.getString(R.string.backup_invalid_transaction) }
        require(debt.strictLong("originalAmountCents") > 0L) { context.getString(R.string.backup_invalid_amount) }
        val walletId = if (debt.isNull("walletId")) null else debt.strictLong("walletId")
        require(walletId == null || walletId in walletIds) { context.getString(R.string.backup_invalid_wallet) }
    }
}

private fun validateDebtPayments(data: JSONObject, context: Context) {
    val payments = data.getJSONArray("debtPayments")
    if (payments.length() == 0) return
    require(data.has("debts")) { context.getString(R.string.backup_invalid_transaction) }
    val debts = data.getJSONArray("debts")
    val transactions = data.getJSONArray("transactions")
    val wallets = data.getJSONArray("wallets")
    val debtById = (0 until debts.length()).map(debts::getJSONObject).associateBy { it.strictLong("id") }
    val txById = (0 until transactions.length()).map(transactions::getJSONObject).associateBy { it.strictLong("id") }
    val currencies = (0 until wallets.length()).map(wallets::getJSONObject)
        .associate { it.strictLong("id") to it.optString("currencyCode", "VND") }
    val splits = data.optJSONArray("billSplits") ?: JSONArray()
    val reserved = mutableSetOf<Long>().apply {
        for (index in 0 until splits.length()) {
            val split = splits.getJSONObject(index)
            add(split.strictLong("transactionId"))
            if (!split.isNull("reconciliationTxId")) add(split.strictLong("reconciliationTxId"))
        }
    }
    val remainingByDebt = mutableMapOf<Long, Long>()
    for (index in 0 until payments.length()) {
        val payment = payments.getJSONObject(index)
        val debtId = payment.strictLong("debtId")
        val debt = requireNotNull(debtById[debtId]) { context.getString(R.string.backup_invalid_transaction) }
        val amount = payment.strictLong("amountCents")
        val remaining = remainingByDebt.getOrPut(debtId) { debt.strictLong("originalAmountCents") }
        require(amount in 1L..remaining) { context.getString(R.string.backup_invalid_amount) }
        remainingByDebt[debtId] = remaining - amount

        val walletId = if (payment.isNull("walletId")) null else payment.strictLong("walletId")
        if (walletId != null) {
            val debtCurrency = if (debt.isNull("walletId")) "VND" else currencies[debt.strictLong("walletId")]
            val paymentCurrency = currencies[walletId]
            require(paymentCurrency != null && paymentCurrency.equals(debtCurrency, ignoreCase = true)) {
                context.getString(R.string.backup_invalid_wallet)
            }
        }
        if (!payment.isNull("transactionId")) {
            val txId = payment.strictLong("transactionId")
            require(reserved.add(txId)) { context.getString(R.string.backup_invalid_transaction) }
            val tx = requireNotNull(txById[txId]) { context.getString(R.string.backup_invalid_transaction) }
            validateDebtPaymentTransaction(debt, tx, walletId, amount, context)
        }
    }
}

private fun validateDebtPaymentTransaction(
    debt: JSONObject,
    tx: JSONObject,
    walletId: Long?,
    amount: Long,
    context: Context,
) {
    val type = when (DebtType.valueOf(debt.getString("type"))) {
        DebtType.LEND -> TransactionType.INCOME
        DebtType.BORROW -> TransactionType.EXPENSE
    }
    require(walletId == tx.strictLong("walletId") && isNonTransferType(tx, type)) {
        context.getString(R.string.backup_invalid_transaction)
    }
    require(tx.strictLong("amountCents") == amount) {
        context.getString(R.string.backup_invalid_amount)
    }
}

internal fun isNonTransferType(transaction: JSONObject, type: TransactionType): Boolean {
    val hasGroup = !transaction.isNull("transferGroupId") &&
        transaction.optString("transferGroupId").isNotBlank()
    return transaction.getString("type") == type.name && !transaction.optBoolean("isInternalTransfer", false) && !hasGroup
}

internal fun requireUniquePositiveIds(data: JSONObject) {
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

private fun JSONObject.strictLong(key: String): Long = when (val value = get(key)) {
    is Int -> value.toLong()
    is Long -> value
    else -> throw IllegalArgumentException("Invalid integer in backup")
}
