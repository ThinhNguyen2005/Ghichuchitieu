package com.notepay.feature.assets.shared

import android.content.Context
import com.notepay.R
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.domain.model.SyncSummary
import com.notepay.domain.repository.SharedWalletCurrencyConflictException
import com.notepay.domain.repository.SharedWalletLedgerConflictException
import com.notepay.domain.shared.SharedWalletPermissionDeniedException
import com.notepay.domain.shared.SharedWalletSessionRequiredException
import kotlinx.coroutines.CancellationException

internal fun Result<SyncSummary>.toSharedWalletSyncFeedback(context: Context): UiFeedback = fold(
    onSuccess = { summary ->
        when {
            summary.hasOutstandingPushes -> UiFeedback(
                message = context.getString(R.string.shared_wallet_sync_incomplete),
                type = FeedbackType.Warning,
            )
            summary.pushedCount == 0 && summary.pulledTransactionsCount == 0 -> UiFeedback(
                message = context.getString(R.string.feedback_outbox_sync_noop),
                type = FeedbackType.Info,
            )
            else -> UiFeedback(
                message = context.resources.getQuantityString(
                    R.plurals.shared_wallet_sync_success,
                    summary.pulledTransactionsCount,
                    summary.pushedCount,
                    summary.pulledTransactionsCount,
                ),
                type = FeedbackType.Success,
            )
        }
    },
    onFailure = { error ->
        if (error is CancellationException) throw error
        val message = when (error) {
            is SharedWalletCurrencyConflictException -> R.string.shared_wallet_sync_currency_conflict
            is SharedWalletLedgerConflictException -> R.string.shared_wallet_sync_incomplete
            is SharedWalletSessionRequiredException -> R.string.shared_wallet_sync_sign_in_required
            is SharedWalletPermissionDeniedException -> R.string.shared_wallet_sync_permission_denied
            else -> R.string.shared_wallet_sync_try_again
        }
        UiFeedback(context.getString(message), type = FeedbackType.Error)
    },
)
