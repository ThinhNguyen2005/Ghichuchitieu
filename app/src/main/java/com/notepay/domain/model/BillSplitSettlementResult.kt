package com.notepay.domain.model

/**
 * Outcome of settling one or more bill splits, optionally reconciled against an existing income
 * transaction inside a single atomic database transaction.
 */
sealed interface BillSplitSettlementResult {
    data class Settled(
        val updatedCount: Int,
        val reconciled: Boolean,
    ) : BillSplitSettlementResult

    data class Partial(
        val updatedCount: Int,
        val requestedCount: Int,
    ) : BillSplitSettlementResult

    data object NothingSettled : BillSplitSettlementResult
    data object InvalidIncomeTransaction : BillSplitSettlementResult
    data object IncomeAlreadyUsed : BillSplitSettlementResult
    data object SharedWalletUnsupported : BillSplitSettlementResult
    data class AmountMismatch(
        val expectedCents: Long,
        val actualCents: Long,
    ) : BillSplitSettlementResult

    data object PartialConflict : BillSplitSettlementResult
}
