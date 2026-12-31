package com.notepay.feature.stats.main

import android.content.Context
import com.notepay.R
import com.notepay.ai.OnDeviceBudgetAdvisor
import com.notepay.core.designsystem.feedback.FeedbackDuration
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.core.designsystem.util.localizedName
import com.notepay.data.local.LedgerAuthority
import com.notepay.domain.analytics.AdvisorAvailability
import com.notepay.domain.analytics.AdvisorCategorySummary
import com.notepay.domain.analytics.AdvisorProvider
import com.notepay.domain.analytics.BudgetAdvisorInput
import com.notepay.domain.analytics.BudgetAdvisorResult
import com.notepay.domain.analytics.SpendingPrediction
import com.notepay.domain.analytics.StatsPeriod
import com.notepay.domain.model.Category
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate

/** Captured at creation, not when an AI/refresh callback happens to run. */
internal class StatsAdvisorOrigin(private val ledgerAuthority: LedgerAuthority?) {
    private val owningPermit = ledgerAuthority?.permit?.value
    fun currentLedgerGeneration(): Boolean =
        ledgerAuthority == null || owningPermit != null && ledgerAuthority.permit.value === owningPermit
    fun mayUseCloudAdvisor(): Boolean = owningPermit?.accountScope == null && currentLedgerGeneration()
}

/** Owns one advisor request generation and its publication, independently of chart and form state. */
internal class StatsAdvisorController(
    private val scope: CoroutineScope,
    private val context: Context,
    private val budgetAdvisor: OnDeviceBudgetAdvisor,
    private val origin: StatsAdvisorOrigin,
    private val currentPeriod: () -> StatsPeriod,
    private val currentToday: () -> LocalDate,
    private val emitFeedback: (UiFeedback) -> Unit,
    private val lock: Any,
) {
    private val mutableState = MutableStateFlow(LocalAdvisorUiState())
    val state = mutableState.asStateFlow()
    private var latestAdvisorRequest: AdvisorRequest? = null

    fun generateLocalAdvice() {
        if (!origin.currentLedgerGeneration()) return
        val request = synchronized(lock) {
            val current = latestAdvisorRequest ?: return
            if (!isCurrentAdvisorRequest(current) || mutableState.value.status == LocalAdvisorStatus.RUNNING) return
            mutableState.update { it.copy(status = LocalAdvisorStatus.RUNNING, result = null) }
            current
        }
        scope.launch {
            try {
                if (!synchronized(lock) { isCurrentAdvisorRequest(request) }) return@launch
                if (!origin.currentLedgerGeneration()) return@launch
                val result = budgetAdvisor.generate(request.toAdvisorInput(context), allowCloud = origin.mayUseCloudAdvisor())
                synchronized(lock) {
                    if (!isCurrentAdvisorRequest(request)) return@synchronized
                    mutableState.update { current -> result.toUiState(current.availability) }
                }
            } catch (cancelled: CancellationException) {
                resetLocalAdviceAfterFailure(request)
                throw cancelled
            } catch (_: Throwable) {
                if (resetLocalAdviceAfterFailure(request)) {
                    emitFeedback(
                        UiFeedback(
                            message = context.getString(R.string.feedback_advisor_failed),
                            actionLabel = context.getString(R.string.action_retry),
                            type = FeedbackType.Error,
                            duration = FeedbackDuration.Long,
                            onAction = ::generateLocalAdvice,
                        ),
                    )
                }
            }
        }
    }

    private fun isCurrentAdvisorRequest(request: AdvisorRequest): Boolean =
        origin.currentLedgerGeneration() && latestAdvisorRequest === request &&
            request.period == currentPeriod() &&
            request.anchorToday == currentToday()

    private fun resetLocalAdviceAfterFailure(request: AdvisorRequest): Boolean = synchronized(lock) {
        if (!isCurrentAdvisorRequest(request)) return@synchronized false
        mutableState.update { current ->
            current.copy(
                status = LocalAdvisorStatus.NOT_REQUESTED,
                result = null,
            )
        }
        true
    }

    suspend fun refreshAdvisorAvailability() {
        val availability = budgetAdvisor.availability(allowCloud = origin.mayUseCloudAdvisor())
        mutableState.update { current ->
            current.copy(
                availability = availability,
            )
        }
    }

    fun updateRequest(request: AdvisorRequest?) = synchronized(lock) {
        if (request != null &&
            (request.period != currentPeriod() || request.anchorToday != currentToday())
        ) return@synchronized
        if (latestAdvisorRequest == request) return@synchronized
        latestAdvisorRequest = request
        // Dữ liệu đã đổi: bỏ kết quả AI cũ nhưng giữ trạng thái khả dụng của model trên máy.
        mutableState.update { current -> LocalAdvisorUiState(availability = current.availability) }
    }
}

internal data class AdvisorRequest(
    val period: StatsPeriod,
    val anchorToday: LocalDate,
    val prediction: SpendingPrediction,
    val budgetLimitInCents: Long?,
    val incomeInCents: Long,
    val categoryShares: List<CategoryShare>,
) {
    data class CategoryShare(
        val category: Category,
        val amountInCents: Long,
        val share: Float,
    )
}

private fun BudgetAdvisorResult.toUiState(availability: AdvisorAvailability): LocalAdvisorUiState =
    LocalAdvisorUiState(
        status = LocalAdvisorStatus.READY,
        result = this,
        availability = when (provider) {
            AdvisorProvider.GEMINI_NANO -> AdvisorAvailability.GEMINI_NANO
            AdvisorProvider.CLOUD_GEMINI -> AdvisorAvailability.CLOUD_GEMINI
            AdvisorProvider.STATISTICAL_FALLBACK -> availability
        },
    )

private fun AdvisorRequest.toAdvisorInput(context: Context): BudgetAdvisorInput = BudgetAdvisorInput(
    prediction = prediction,
    budgetLimitInCents = budgetLimitInCents,
    incomeThisMonthInCents = incomeInCents,
    categories = categoryShares.map { share ->
        AdvisorCategorySummary(
            name = share.category.localizedName(context),
            amountInCents = share.amountInCents,
            share = share.share.toDouble(),
        )
    },
)
