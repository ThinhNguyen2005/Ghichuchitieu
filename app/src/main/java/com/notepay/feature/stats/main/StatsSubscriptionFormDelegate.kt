package com.notepay.feature.stats.main

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import com.notepay.R
import com.notepay.core.designsystem.feedback.FeedbackDuration
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.domain.model.Subscription
import com.notepay.domain.repository.SubscriptionRepository
import com.notepay.feature.transaction.form.calculator.AmountParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Form state + persistence delegate for adding a detected subscription directly from [StatsViewModel].
 */
internal class StatsSubscriptionFormDelegate(
    private val scope: CoroutineScope,
    private val context: Context,
    private val subscriptionRepo: SubscriptionRepository,
    private val emitFeedback: suspend (UiFeedback) -> Unit,
    private val savedStateHandle: SavedStateHandle,
    private val ledgerOrigin: com.notepay.data.local.LedgerUiOrigin = com.notepay.data.local.LedgerUiOrigin(null),
) {
    private val _addSubForm = MutableStateFlow(restoreForm())
    val addSubForm: StateFlow<StatsAddSubscriptionFormState> = _addSubForm.asStateFlow()

    fun show(subscription: DetectedSubscription) {
        updateForm(StatsAddSubscriptionFormState(
            name = subscription.name,
            amountInput = (subscription.amount.amountInCents / 100).toString(),
            category = subscription.category.id,
            nextDueEpochMs = subscription.possibleNextDueDate,
            isVisible = true,
        ))
    }

    fun updateName(name: String) {
        updateForm { it.copy(name = name) }
    }

    fun updateAmount(amountInput: String) {
        updateForm { it.copy(amountInput = amountInput) }
    }

    fun updateRepeatMonths(months: Int) {
        updateForm { it.copy(repeatMonths = months) }
    }

    fun updateRemindDays(days: Int) {
        updateForm { it.copy(remindDaysBefore = days) }
    }

    fun updateNote(note: String) {
        updateForm { it.copy(note = note) }
    }

    fun updateCategory(categoryId: String) {
        updateForm { it.copy(category = categoryId) }
    }

    fun updateNextDueDate(dateMs: Long) {
        updateForm { it.copy(nextDueEpochMs = dateMs) }
    }

    fun dismiss() {
        updateForm(StatsAddSubscriptionFormState())
    }

    private fun updateForm(form: StatsAddSubscriptionFormState) {
        _addSubForm.value = form
        savedStateHandle[KEY_NAME] = form.name
        savedStateHandle[KEY_AMOUNT] = form.amountInput
        savedStateHandle[KEY_REPEAT_MONTHS] = form.repeatMonths
        savedStateHandle[KEY_REMIND_DAYS] = form.remindDaysBefore
        savedStateHandle[KEY_NOTE] = form.note
        savedStateHandle[KEY_CATEGORY] = form.category
        savedStateHandle[KEY_NEXT_DUE] = form.nextDueEpochMs
        savedStateHandle[KEY_VISIBLE] = form.isVisible
    }

    private fun updateForm(transform: (StatsAddSubscriptionFormState) -> StatsAddSubscriptionFormState) {
        updateForm(transform(_addSubForm.value))
    }

    private fun restoreForm() = StatsAddSubscriptionFormState(
        name = savedStateHandle[KEY_NAME] ?: "",
        amountInput = savedStateHandle[KEY_AMOUNT] ?: "",
        repeatMonths = savedStateHandle[KEY_REPEAT_MONTHS] ?: 1,
        remindDaysBefore = savedStateHandle[KEY_REMIND_DAYS] ?: 3,
        note = savedStateHandle[KEY_NOTE] ?: "",
        category = savedStateHandle[KEY_CATEGORY] ?: "subscription",
        nextDueEpochMs = savedStateHandle[KEY_NEXT_DUE] ?: Clock.System.now().toEpochMilliseconds(),
        isVisible = savedStateHandle[KEY_VISIBLE] ?: false,
    )

    fun save() {
        val form = _addSubForm.value
        if (!form.canSave) return
        val amount = AmountParser.parse(form.amountInput).amount ?: return
        val subscription = Subscription(
            name = form.name.trim(),
            amount = amount,
            category = form.category,
            nextDueDate = Instant.fromEpochMilliseconds(form.nextDueEpochMs),
            repeatMonths = form.repeatMonths,
            remindDaysBefore = form.remindDaysBefore,
            note = form.note,
        )
        dismiss()
        persist(subscription)
    }

    private fun persist(subscription: Subscription) {
        scope.launch {
            try {
                ledgerOrigin.run { subscriptionRepo.upsert(subscription) }
                emitFeedback(
                    UiFeedback(
                        message = context.getString(R.string.feedback_subscription_saved),
                        type = FeedbackType.Success,
                    ),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emitFeedback(
                    UiFeedback(
                        message = context.getString(R.string.feedback_subscription_save_failed),
                        actionLabel = context.getString(R.string.action_retry),
                        type = FeedbackType.Error,
                        duration = FeedbackDuration.Long,
                        onAction = { persist(subscription) },
                    ),
                )
            }
        }
    }

    private companion object {
        const val KEY_NAME = "stats_subscription.name"
        const val KEY_AMOUNT = "stats_subscription.amount"
        const val KEY_REPEAT_MONTHS = "stats_subscription.repeat_months"
        const val KEY_REMIND_DAYS = "stats_subscription.remind_days"
        const val KEY_NOTE = "stats_subscription.note"
        const val KEY_CATEGORY = "stats_subscription.category"
        const val KEY_NEXT_DUE = "stats_subscription.next_due"
        const val KEY_VISIBLE = "stats_subscription.visible"
    }
}

data class StatsAddSubscriptionFormState(
    val name: String = "",
    val amountInput: String = "",
    val repeatMonths: Int = 1,
    val remindDaysBefore: Int = 3,
    val note: String = "",
    val category: String = "subscription",
    val nextDueEpochMs: Long = Clock.System.now().toEpochMilliseconds(),
    val isVisible: Boolean = false,
) {
    val isValidAmount: Boolean get() = AmountParser.parse(amountInput).amount != null
    val canSave: Boolean get() = name.isNotBlank() && isValidAmount
}
