package com.notepay.domain.model

/** Counts only. No identity, monetary values, wallet IDs, or raw UNKNOWN data. */
data class LocalDebtReviewMetadata(
    val localReviewDebts: Long,
    val localReviewPayments: Long,
    val unknownDebts: Long,
    val unknownPayments: Long,
) {
    val hasUnknownHistory: Boolean get() = unknownDebts > 0L || unknownPayments > 0L
    val hasExportableCounts: Boolean get() = localReviewDebts > 0L || localReviewPayments > 0L || hasUnknownHistory

    fun isBounded(): Boolean =
        listOf(localReviewDebts, localReviewPayments, unknownDebts, unknownPayments).all { it in 0L..MAX_COUNT }

    companion object {
        private const val MAX_COUNT = 1_000_000L
    }
}
