package com.notepay.core.navigation

import androidx.compose.material3.SnackbarHostState
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.core.designsystem.feedback.showFeedback
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Confirmation and follow-up feedback belongs to one destination visit.
 * A back stack entry can resume again after leaving, so entry identity alone
 * cannot authorize an old action or warning.
 */
internal class DestinationFeedbackLifetime(private val hostState: SnackbarHostState) {
    private var visit = 0L
    private var activeJob: Job? = null

    fun destinationChanged() {
        visit++
        activeJob?.cancel()
        activeJob = null
    }

    fun showAfterReturn(
        scope: CoroutineScope,
        primary: UiFeedback,
        followUp: UiFeedback? = null,
        awaitDestination: suspend () -> Boolean,
        isDestinationCurrent: () -> Boolean,
        beforeShow: () -> Unit = {},
    ) {
        activeJob?.cancel()
        val ownerVisit = visit
        activeJob = scope.launch {
            if (!awaitDestination() || ownerVisit != visit || !isDestinationCurrent()) return@launch
            beforeShow()
            val actionPerformed = hostState.showFeedback(primary)
            if (actionPerformed || followUp == null) return@launch
            if (ownerVisit == visit && isDestinationCurrent()) {
                hostState.showFeedback(followUp)
            }
        }
    }
}
