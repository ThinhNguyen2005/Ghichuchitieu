package com.notepay.feature.subscription.main

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import com.notepay.data.local.LedgerAuthority
import com.notepay.data.local.LedgerUiOrigin
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.notepay.R
import com.notepay.core.designsystem.feedback.FeedbackDuration
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.domain.model.Category
import com.notepay.domain.model.Subscription
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.repository.SubscriptionRepository
import com.notepay.domain.repository.TransactionRepository
import com.notepay.domain.repository.WalletRepository
import com.notepay.domain.usecase.AddTransactionUseCase
import com.notepay.feature.transaction.form.calculator.AmountParser
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import javax.inject.Inject
import kotlin.time.Instant

data class SubscriptionUiState(
    val allSubscriptions: List<Subscription> = emptyList(),
    val upcomingSubscriptions: List<Subscription> = emptyList(),
    val calendarTransactions: Map<LocalDate, List<Transaction>> = emptyMap(),
    val calendarSubscriptions: Map<LocalDate, List<Subscription>> = emptyMap(),
    val recentTransactions: List<Transaction> = emptyList(),
    val isLoading: Boolean = true,
)

// Dialog state tách riêng để tránh recompose toàn bộ
data class AddSubscriptionDialogState(
    val isVisible: Boolean = false,
    val name: String = "",
    val amountInput: String = "",
    val repeatMonths: Int = 1,
    val remindDaysBefore: Int = 3,
    val note: String = "",
    val category: String = "subscription",
    val dueDateLabel: String = "",
    val nextDueEpochMs: Long = Clock.System.now().plus(30.days).toEpochMilliseconds(),
    val prefillName: String? = null,
    val prefillAmountCents: Long? = null,
) {
    val isValidAmount: Boolean get() = AmountParser.parse(amountInput).amount != null
    val canSave: Boolean get() = name.isNotBlank() && isValidAmount
}

@HiltViewModel
class SubscriptionViewModel internal constructor(
    private val subscriptionRepository: SubscriptionRepository,
    private val transactionRepository: TransactionRepository,
    private val context: Context,
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
    private val addTransactionUseCase: AddTransactionUseCase? = null,
    private val walletRepository: WalletRepository? = null,
    private val clock: Clock = Clock.System,
    private val timeZone: TimeZone = TimeZone.currentSystemDefault(),
    private val ledgerAuthority: LedgerAuthority? = null,
) : ViewModel() {

    @Inject
    constructor(
        subscriptionRepository: SubscriptionRepository,
        transactionRepository: TransactionRepository,
        @ApplicationContext context: Context,
        savedStateHandle: SavedStateHandle,
        addTransactionUseCase: AddTransactionUseCase,
        walletRepository: WalletRepository,
        ledgerAuthority: LedgerAuthority,
    ) : this(
        subscriptionRepository,
        transactionRepository,
        context,
        savedStateHandle,
        addTransactionUseCase,
        walletRepository,
        Clock.System,
        TimeZone.currentSystemDefault(),
        ledgerAuthority,
    )

    private val ledgerOrigin=LedgerUiOrigin(ledgerAuthority,savedStateHandle)
    private val _feedback = MutableSharedFlow<UiFeedback>(extraBufferCapacity = 1)
    val feedback = _feedback.asSharedFlow()

    private val _dialogState = MutableStateFlow(restoreDialogState())
    private val _selectedTab = MutableStateFlow(0)
    val selectedTab = _selectedTab.asStateFlow()
    val dialogState = _dialogState.asStateFlow()

    private val refreshTrigger = MutableStateFlow(0)

    @OptIn(ExperimentalCoroutinesApi::class)
    val state = refreshTrigger.flatMapLatest {
        val now = clock.now()
        val upcomingLimit = now.plus(UPCOMING_WINDOW_DAYS.days)
        val twelveMonthsAgoMs = now.minus(TRANSACTION_HISTORY_MONTHS, DateTimeUnit.MONTH, timeZone)
            .toEpochMilliseconds()
        combine(
            subscriptionRepository.observeAll(),
            subscriptionRepository.observeUpcoming(upcomingLimit),
            transactionRepository.observeByRange(twelveMonthsAgoMs, Long.MAX_VALUE),
        ) { all, upcoming, transactions ->
            val txByDate = transactions.groupBy { it.occurredAt.toLocalDateTime(timeZone).date }
            val subByDate = all
                .filter { it.isActive }
                .groupBy { it.nextDueDate.toLocalDateTime(timeZone).date }
            // 8 giao dịch expense gần nhất để gợi ý prefill nhắc nhở
            val recent = transactions
                .filter { it.type == TransactionType.EXPENSE }
                .sortedByDescending { it.occurredAt }
                .take(RECENT_EXPENSE_LIMIT)
            SubscriptionUiState(
                allSubscriptions = all,
                upcomingSubscriptions = upcoming,
                calendarTransactions = txByDate,
                calendarSubscriptions = subByDate,
                recentTransactions = recent,
                isLoading = false,
            )
        }
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        SubscriptionUiState(),
    )

    fun refreshTimeWindow() {
        refreshTrigger.update { it + 1 }
    }

    fun showAddDialog(
        prefillName: String? = null,
        prefillAmountCents: Long? = null,
    ) {
        val sanitizedName = prefillName?.trim().orEmpty()
        val validCents = prefillAmountCents?.takeIf { it > 0L }
        val sanitizedAmount = validCents
            ?.let { it / 100L }
            ?.takeIf { it > 0L }
            ?.toString()
            .orEmpty()
        updateDialogState {
            AddSubscriptionDialogState(
                isVisible = true,
                name = sanitizedName,
                amountInput = sanitizedAmount,
                prefillName = sanitizedName.ifEmpty { null },
                prefillAmountCents = validCents,
            )
        }
    }

    fun dismissAddDialog() {
        _dialogState.value = AddSubscriptionDialogState(isVisible = false)
        clearSavedDialogState()
    }

    fun onNameChanged(name: String) = updateDialogState { it.copy(name = name) }
    fun onAmountChanged(input: String) = updateDialogState { it.copy(amountInput = input.filter(Char::isDigit)) }
    fun onRepeatMonthsChanged(months: Int) = updateDialogState { it.copy(repeatMonths = months) }
    fun onRemindDaysChanged(days: Int) = updateDialogState { it.copy(remindDaysBefore = days) }
    fun onNoteChanged(note: String) = updateDialogState {
        it.copy(note = note.take(Transaction.MAX_NOTE_LENGTH))
    }
    fun onNextDueDateChanged(epochMs: Long) = updateDialogState { it.copy(nextDueEpochMs = epochMs) }
    fun onCategoryChanged(category: String) = updateDialogState { it.copy(category = category) }

    /**
     * Prefill form từ 1 giao dịch: tên = ghi chú (hoặc category), số tiền = amount.
     * Dùng khi user chọn "Tạo nhắc nhở" từ TransactionDetailScreen.
     */
    fun setPrefill(name: String, amountCents: Long, category: String) {
        updateDialogState {
            AddSubscriptionDialogState(
                isVisible = true,
                name = name,
                amountInput = (amountCents / 100).toString(),
                repeatMonths = 1,
                remindDaysBefore = 3,
                note = "",
                category = category,
            )
        }
    }

    private inline fun updateDialogState(
        transform: (AddSubscriptionDialogState) -> AddSubscriptionDialogState,
    ) {
        var nextState: AddSubscriptionDialogState? = null
        _dialogState.update { current ->
            transform(current).also { nextState = it }
        }
        nextState?.let { state ->
            savedStateHandle[KEY_SUB_VISIBLE] = state.isVisible
            savedStateHandle[KEY_SUB_NAME] = state.name
            savedStateHandle[KEY_SUB_AMOUNT] = state.amountInput
            savedStateHandle[KEY_SUB_REPEAT_MONTHS] = state.repeatMonths
            savedStateHandle[KEY_SUB_REMIND_DAYS] = state.remindDaysBefore
            savedStateHandle[KEY_SUB_NOTE] = state.note
            savedStateHandle[KEY_SUB_CATEGORY] = state.category
            savedStateHandle[KEY_SUB_NEXT_DUE] = state.nextDueEpochMs
        }
    }

    private fun clearSavedDialogState() {
        savedStateHandle.remove<Boolean>(KEY_SUB_VISIBLE)
        savedStateHandle.remove<String>(KEY_SUB_NAME)
        savedStateHandle.remove<String>(KEY_SUB_AMOUNT)
        savedStateHandle.remove<Int>(KEY_SUB_REPEAT_MONTHS)
        savedStateHandle.remove<Int>(KEY_SUB_REMIND_DAYS)
        savedStateHandle.remove<String>(KEY_SUB_NOTE)
        savedStateHandle.remove<String>(KEY_SUB_CATEGORY)
        savedStateHandle.remove<Long>(KEY_SUB_NEXT_DUE)
    }

    private fun restoreDialogState(): AddSubscriptionDialogState = AddSubscriptionDialogState(
        isVisible = savedStateHandle.get<Boolean>(KEY_SUB_VISIBLE) == true,
        name = savedStateHandle.get<String>(KEY_SUB_NAME).orEmpty(),
        amountInput = savedStateHandle.get<String>(KEY_SUB_AMOUNT).orEmpty(),
        repeatMonths = savedStateHandle.get<Int>(KEY_SUB_REPEAT_MONTHS) ?: 1,
        remindDaysBefore = savedStateHandle.get<Int>(KEY_SUB_REMIND_DAYS) ?: 3,
        note = savedStateHandle.get<String>(KEY_SUB_NOTE).orEmpty(),
        category = savedStateHandle.get<String>(KEY_SUB_CATEGORY) ?: "subscription",
        nextDueEpochMs = savedStateHandle.get<Long>(KEY_SUB_NEXT_DUE)
            ?: clock.now().plus(30.days).toEpochMilliseconds(),
    )

    private companion object {
        const val UPCOMING_WINDOW_DAYS = 7
        const val TRANSACTION_HISTORY_MONTHS = 12
        const val RECENT_EXPENSE_LIMIT = 8
        const val KEY_SUB_VISIBLE = "sub_dialog_visible"
        const val KEY_SUB_NAME = "sub_dialog_name"
        const val KEY_SUB_AMOUNT = "sub_dialog_amount"
        const val KEY_SUB_REPEAT_MONTHS = "sub_dialog_repeat_months"
        const val KEY_SUB_REMIND_DAYS = "sub_dialog_remind_days"
        const val KEY_SUB_NOTE = "sub_dialog_note"
        const val KEY_SUB_CATEGORY = "sub_dialog_category"
        const val KEY_SUB_NEXT_DUE = "sub_dialog_next_due"
    }

    fun saveSubscription() {
        val dialog = _dialogState.value
        if (!dialog.canSave) return
        val amount = AmountParser.parse(dialog.amountInput).amount ?: return
        val subscription = Subscription(
            name = dialog.name.trim(),
            amount = amount,
            category = dialog.category,
            nextDueDate = Instant.fromEpochMilliseconds(dialog.nextDueEpochMs),
            repeatMonths = dialog.repeatMonths,
            remindDaysBefore = dialog.remindDaysBefore,
            note = dialog.note.trim(),
        )
        dismissAddDialog()
        persistSubscription(subscription)
    }

    private fun persistSubscription(subscription: Subscription) {
        viewModelScope.launch {
            try {
                ledgerOrigin.run { subscriptionRepository.upsert(subscription) }
                _feedback.emit(
                    UiFeedback(
                        message = context.getString(R.string.feedback_subscription_saved),
                        type = FeedbackType.Success,
                    ),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _feedback.emit(
                    UiFeedback(
                        message = context.getString(R.string.feedback_subscription_save_failed),
                        actionLabel = context.getString(R.string.action_retry),
                        type = FeedbackType.Error,
                        duration = FeedbackDuration.Long,
                        onAction = { persistSubscription(subscription) },
                    ),
                )
            }
        }
    }

    fun renewSubscription(subscription: Subscription, recordExpense: Boolean = false) {
        viewModelScope.launch {
            try {
                ledgerOrigin.run {
                    val nextDue = subscription.nextDueDate.plus(
                        subscription.repeatMonths, DateTimeUnit.MONTH, timeZone,
                    )
                    val authority = ledgerAuthority
                    if (authority == null) {
                        // Isolated UI fixtures; production always injects authority.
                        if (recordExpense) recordRenewalExpenseIfPossible(subscription)
                        subscriptionRepository.updateNextDueDate(subscription.id, nextDue)
                    } else {
                        val expense = if (recordExpense) renewalExpense(subscription, localOnly = true) else null
                        val origin = ledgerOrigin.snapshot() ?: throw com.notepay.domain.model.StaleLedgerDraftException()
                        authority.transact(origin) {
                            val persisted = checkNotNull(subscriptionRepository.getById(subscription.id))
                            check(persisted == subscription) { "Subscription changed; reopen renewal" }
                            if (expense != null) {
                                val wallet = checkNotNull(walletRepository?.getById(expense.walletId))
                                check(!wallet.isShared && !wallet.isArchived && wallet.remoteId == null) {
                                    "Local wallet required for renewal"
                                }
                                checkNotNull(addTransactionUseCase).invokeInTransaction(expense)
                            }
                            subscriptionRepository.updateNextDueDate(subscription.id, nextDue)
                        }
                        if (expense != null && ledgerOrigin.isCurrent()) {
                            try {
                                checkNotNull(addTransactionUseCase).afterTransactionCommitted(expense)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                // The ledger renewal committed; notification failure must not request another payment.
                            }
                        }
                    }
                }
                if (!ledgerOrigin.isCurrent()) return@launch
                _feedback.emit(
                    UiFeedback(
                        message = context.getString(R.string.feedback_subscription_renewed),
                        type = FeedbackType.Success,
                    ),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _feedback.emit(
                    UiFeedback(
                        message = context.getString(R.string.feedback_subscription_renew_failed),
                        actionLabel = context.getString(R.string.action_retry),
                        type = FeedbackType.Error,
                        duration = FeedbackDuration.Long,
                        onAction = { renewSubscription(subscription, recordExpense) },
                    ),
                )
            }
        }
    }

    private suspend fun recordRenewalExpenseIfPossible(subscription: Subscription) {
        val addTransaction = addTransactionUseCase ?: return
        addTransaction(renewalExpense(subscription, localOnly = false)).getOrThrow()
    }

    private suspend fun renewalExpense(subscription: Subscription, localOnly: Boolean): Transaction {
        val wallets = checkNotNull(walletRepository)
        val active = wallets.observeActive().firstOrNull()
        val activeWallet = if (!localOnly) active ?: wallets.observeAll().firstOrNull()?.firstOrNull()
        else active?.takeIf { !it.isShared && !it.isArchived && it.remoteId == null }
            ?: wallets.observeAll().firstOrNull()?.firstOrNull { !it.isShared && !it.isArchived && it.remoteId == null }
        val category = Category.getAll().firstOrNull { it.id == subscription.category }
            ?: Category.DEFAULT_EXPENSE
        return Transaction(
            id = 0L,
            amount = subscription.amount,
            type = TransactionType.EXPENSE,
            category = category,
            note = subscription.name.take(Transaction.MAX_NOTE_LENGTH),
            occurredAt = clock.now(),
            walletId = checkNotNull(activeWallet) { "Local wallet unavailable" }.id,
        )
    }

    fun deleteSubscription(id: Long) {
        val deletedSub = state.value.allSubscriptions.firstOrNull { it.id == id }
        viewModelScope.launch {
            try {
                ledgerOrigin.run { subscriptionRepository.delete(id) }
                val canUndo = deletedSub != null
                _feedback.emit(
                    UiFeedback(
                        message = context.getString(R.string.feedback_subscription_deleted),
                        actionLabel = if (canUndo) context.getString(R.string.feedback_undo) else null,
                        type = FeedbackType.Success,
                        duration = if (canUndo) FeedbackDuration.Long else FeedbackDuration.Short,
                        onAction = deletedSub?.let { sub -> { restoreSubscription(sub) } },
                    ),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _feedback.emit(
                    UiFeedback(
                        message = context.getString(R.string.feedback_subscription_delete_failed),
                        actionLabel = context.getString(R.string.action_retry),
                        type = FeedbackType.Error,
                        duration = FeedbackDuration.Long,
                        onAction = { deleteSubscription(id) },
                    ),
                )
            }
        }
    }

    private fun restoreSubscription(subscription: Subscription) {
        viewModelScope.launch {
            try {
                ledgerOrigin.run { subscriptionRepository.upsert(subscription.copy(id = 0L)) }
                _feedback.emit(
                    UiFeedback(
                        message = context.getString(R.string.feedback_subscription_restored),
                        type = FeedbackType.Success,
                    ),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _feedback.emit(
                    UiFeedback(
                        message = context.getString(R.string.feedback_subscription_restore_failed),
                        actionLabel = context.getString(R.string.action_retry),
                        type = FeedbackType.Error,
                        duration = FeedbackDuration.Long,
                        onAction = { restoreSubscription(subscription) },
                    ),
                )
            }
        }
    }

    // Tab selection handling
    fun setSelectedTab(index: Int) {
        _selectedTab.value = index
    }
}
