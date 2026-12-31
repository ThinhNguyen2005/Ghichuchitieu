package com.notepay.data.local.dao

/**
 * Only aggregate count is exposed. Unknown legacy rows are not ordinary
 * active-account financial data and may not be exported in plaintext.
 */
data class QuarantineSummary(
    val wallets: Long,
    val transactions: Long,
    val splits: Long,
    val debts: Long,
    val payments: Long,
    val queuedChanges: Long,
) {
    val total: Long get() = wallets + transactions + splits + debts + payments + queuedChanges
}
