package com.notepay.feature.billsplit.main

import androidx.compose.runtime.Immutable
import com.notepay.domain.model.BillSplit
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.VietQrBank
import com.notepay.domain.model.Wallet

@Immutable
data class BillSplitUiState(
    val unpaidSplits: List<BillSplitItemState> = emptyList(),
    val paidSplits: List<BillSplitItemState> = emptyList(),
    val recentTransactions: List<Transaction> = emptyList(),
    val wallets: List<Wallet> = emptyList(),
    val activeWallet: Wallet? = null,
    val banks: List<VietQrBank> = emptyList(),
    val isLoading: Boolean = true,
)

@Immutable
data class BillSplitItemState(
    val split: BillSplit,
    val parentTransaction: Transaction?,
    val wallet: Wallet? = null,
)

internal enum class BillSplitCreateStatus { Saving, Saved, Failed, ChangedAfterSave, StaleDraft }

@Immutable
internal data class BillSplitCreateSubmission(val requestId: String, val epoch: String, val status: BillSplitCreateStatus)
