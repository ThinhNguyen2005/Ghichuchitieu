package com.notepay.feature.debt.management

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.notepay.R
import com.notepay.core.designsystem.feedback.FeedbackDuration
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.UiFeedback
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/** Acknowledges the committed draft only while the owning screen is resumed. */
@Composable
internal fun ObserveDebtCreationOutcome(
    outcomes: Flow<DebtUiEvent.DebtCreated>,
    onAcknowledge: (Long) -> Boolean,
    onDismissDraft: () -> Unit,
    onViewDebt: (Long) -> Unit,
    onFeedback: suspend (UiFeedback) -> Boolean,
    activeDraftId: String? = null,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentDraftId by rememberUpdatedState(activeDraftId)
    val currentAcknowledge by rememberUpdatedState(onAcknowledge)
    val currentDismissDraft by rememberUpdatedState(onDismissDraft)
    val currentViewDebt by rememberUpdatedState(onViewDebt)
    val currentFeedback by rememberUpdatedState(onFeedback)
    val debtCreatedMessage = stringResource(R.string.debt_create_success)
    val viewDebtLabel = stringResource(R.string.action_view_debt)
    val scope = rememberCoroutineScope()

    LaunchedEffect(outcomes, lifecycleOwner) {
        // Rotation can detach or pause the prior Activity before the DB commits.
        // A resumed collector dismisses the draft, then acknowledges its outcome.
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            outcomes.collect { outcome ->
                if (outcome.draftId == currentDraftId) currentDismissDraft()
                if (currentAcknowledge(outcome.debtId)) {
                    scope.launch {
                        currentFeedback(
                            UiFeedback(
                                message = debtCreatedMessage,
                                actionLabel = viewDebtLabel,
                                type = FeedbackType.Success,
                                duration = FeedbackDuration.Long,
                                onAction = { currentViewDebt(outcome.debtId) },
                            ),
                        )
                    }
                }
            }
        }
    }
}
