package com.notepay.feature.assets.shared

import android.content.Context
import com.google.common.truth.Truth.assertThat
import com.notepay.R
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.domain.model.SyncSummary
import com.notepay.domain.repository.SharedWalletCurrencyConflictException
import com.notepay.domain.shared.SharedWalletPermissionDeniedException
import com.notepay.domain.shared.SharedWalletSessionRequiredException
import io.mockk.every
import io.mockk.mockk
import org.junit.Test
import java.io.IOException

class SharedWalletSyncFeedbackTest {
    private val context = mockk<Context> {
        every { getString(R.string.shared_wallet_sync_incomplete) } returns "incomplete"
        every { getString(R.string.shared_wallet_sync_currency_conflict) } returns "currency conflict"
        every { getString(R.string.feedback_outbox_sync_noop) } returns "no changes"
        every { getString(R.string.shared_wallet_sync_sign_in_required) } returns "sign in"
        every { getString(R.string.shared_wallet_sync_permission_denied) } returns "no permission"
        every { getString(R.string.shared_wallet_sync_try_again) } returns "try again"
    }

    @Test
    fun partialAndExhaustedOutboxAreNeverReportedAsFullySynced() {
        val outcomes = listOf(
            SyncSummary(pushedCount = 1, failedPushCount = 1, pendingPushCount = 1),
            SyncSummary(pendingPushCount = 1),
        )
        for (summary in outcomes) {
            val feedback = Result.success(summary).toSharedWalletSyncFeedback(context)
            assertThat(feedback.type).isEqualTo(FeedbackType.Warning)
            assertThat(feedback.message).isEqualTo("incomplete")
        }
        assertThat(Result.success(SyncSummary()).toSharedWalletSyncFeedback(context).message).isEqualTo("no changes")
    }

    @Test
    fun rawRequestErrorsCannotLeakToSyncFeedback() {
        val cases = mapOf(
            SharedWalletCurrencyConflictException() to "currency conflict",
            SharedWalletSessionRequiredException() to "sign in",
            SharedWalletPermissionDeniedException("Synthetic private marker") to "no permission",
            IOException("Synthetic transport marker") to "try again",
        )
        for ((error, message) in cases) {
            val feedback = Result.failure<SyncSummary>(error).toSharedWalletSyncFeedback(context)
            assertThat(feedback.type).isEqualTo(FeedbackType.Error)
            assertThat(feedback.message).isEqualTo(message)
        }
    }
}
