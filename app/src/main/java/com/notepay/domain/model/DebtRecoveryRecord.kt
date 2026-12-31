package com.notepay.domain.model

/** Historical records are not editable, payable, exportable as a normal backup, or included in debt totals. */
data class DebtRecoveryRecord(
    val debtId: Long,
    val personName: String?,
    val recordedPaymentCount: Long,
    val isSharedHistory: Boolean,
)

class SharedDebtUnsupportedException : IllegalArgumentException("Debt ledger requires a personal wallet")

class DebtRecoveryReadOnlyException : IllegalArgumentException("Debt history requires read-only review")
