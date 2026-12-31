package com.notepay.data.local.model

/** Minimal exact ledger projection for an explicit balance adjustment. */
data class WalletBalanceEntry(
    val amountCents: Long,
    val type: String,
)
