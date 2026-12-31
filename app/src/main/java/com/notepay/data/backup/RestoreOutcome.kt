package com.notepay.data.backup

enum class RestorePhase {
    IDLE,
    LEDGER_COMMITTED,
    SETTINGS_APPLIED,
}

sealed interface RestoreOutcome {
    data object Complete : RestoreOutcome
    data object NoPending : RestoreOutcome
    data class Pending(val phase: RestorePhase, val journalUnavailable: Boolean = false) : RestoreOutcome

    /** No ledger, settings, ownership, or original file is modified. */
    data class LegacyPreview(
        val version: Int,
        val walletCount: Int,
        val transactionCount: Int,
        val billSplitCount: Int,
        val debtCount: Int,
        val paymentCount: Int,
        val subscriptionCount: Int,
    ) : RestoreOutcome
}

enum class RestoreBlockReason { UNSAFE_LOCAL_SCOPE, RESTORE_PENDING, STORAGE_UNAVAILABLE, INVALID_BACKUP }

class RestoreBlockedException(val reason: RestoreBlockReason) : IllegalStateException(reason.name)
