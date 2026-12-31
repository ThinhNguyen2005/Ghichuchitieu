package com.notepay.feature.debt.management

import androidx.compose.runtime.Immutable
import com.notepay.domain.model.Wallet
import com.notepay.domain.model.DebtType
import com.notepay.domain.model.DebtWithHistory
import com.notepay.domain.model.DebtRecoveryRecord
import com.notepay.domain.model.LocalDebtReviewMetadata
import com.notepay.domain.usecase.debt.DebtSummary

@Immutable
data class DebtUiState(
    val debts: List<DebtWithHistory> = emptyList(),
    val selectedTab: DebtType? = null, // null = Tất cả, LEND = Cần thu, BORROW = Cần trả
    val onlyUnsettled: Boolean = true,
    val searchQuery: String = "",
    val summary: DebtSummary? = null,
    val wallets: List<Wallet> = emptyList(),
    val isLoading: Boolean = false,
    val isSubmitting: Boolean = false,
    val recoveryRecords: List<DebtRecoveryRecord> = emptyList(),
    val reviewMetadata: LocalDebtReviewMetadata? = null,
) {
    val hasReviewHistory: Boolean get() = recoveryRecords.isNotEmpty() || reviewMetadata?.hasExportableCounts == true
}
