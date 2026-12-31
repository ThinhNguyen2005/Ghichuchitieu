package com.notepay.feature.transaction.list

import com.notepay.domain.model.ReconciledTransactionException
import android.content.Context
import androidx.lifecycle.SavedStateHandle
import com.notepay.data.local.LedgerAuthority
import com.notepay.data.local.LedgerUiOrigin
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.notepay.R
import com.notepay.di.IoDispatcher
import com.notepay.domain.model.Category
import com.notepay.domain.money.Money
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.repository.SharedWalletRepository
import com.notepay.domain.repository.WalletRepository
import com.notepay.domain.usecase.AddTransactionUseCase
import com.notepay.domain.usecase.DeleteTransactionUseCase
import com.notepay.domain.usecase.GetTransactionsUseCase
import com.notepay.core.designsystem.feedback.FeedbackDuration
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.core.designsystem.formatter.TransactionDateHeaderFormatter
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.time.Clock
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import com.notepay.data.datastore.AppSettingsDataStore
import com.notepay.feature.transaction.component.DateRangePreset
import com.notepay.core.designsystem.util.categoryNameRes
import kotlinx.coroutines.flow.StateFlow
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import javax.inject.Inject

@HiltViewModel
class TransactionListViewModel internal constructor(
    getTransactions: GetTransactionsUseCase,
    private val deleteTransaction: DeleteTransactionUseCase,
    private val addTransaction: AddTransactionUseCase,
    private val walletRepository: WalletRepository,
    private val ioDispatcher: CoroutineDispatcher,
    private val savedStateHandle: SavedStateHandle,
    private val appSettingsDataStore: AppSettingsDataStore? = null,
    private val sharedWalletRepository: SharedWalletRepository? = null,
    private val getString: (Int) -> String,
    private val getStringArray: (Int) -> Array<String> = { emptyArray() },
    private val ledgerAuthority: LedgerAuthority? = null,
) : ViewModel() {

    @Suppress("LongParameterList")
    @Inject
    constructor(
        getTransactions: GetTransactionsUseCase,
        deleteTransaction: DeleteTransactionUseCase,
        addTransaction: AddTransactionUseCase,
        walletRepository: WalletRepository,
        appSettingsDataStore: AppSettingsDataStore,
        sharedWalletRepository: SharedWalletRepository,
        savedStateHandle: SavedStateHandle,
        @ApplicationContext context: Context,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        ledgerAuthority: LedgerAuthority,
    ) : this(
        getTransactions = getTransactions,
        deleteTransaction = deleteTransaction,
        addTransaction = addTransaction,
        walletRepository = walletRepository,
        ioDispatcher = ioDispatcher,
        savedStateHandle = savedStateHandle,
        appSettingsDataStore = appSettingsDataStore,
        sharedWalletRepository = sharedWalletRepository,
        getString = context::getString,
        getStringArray = { resId -> context.resources.getStringArray(resId) },
        ledgerAuthority = ledgerAuthority,
    )

    val hapticFeedbackEnabled: StateFlow<Boolean> = appSettingsDataStore?.hapticFeedbackEnabled?.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = true,
    ) ?: MutableStateFlow(true)

    private val initialWalletId: Long? =
        savedStateHandle.get<String>("walletId")?.toLongOrNull()
            ?: savedStateHandle.get<Long>("walletId")

    private val filters = MutableStateFlow(
        TransactionListFilters(selectedWalletId = initialWalletId)
    )
    private val ledgerOrigin=LedgerUiOrigin(ledgerAuthority,savedStateHandle)
    private val actionState = MutableStateFlow(TransactionListActionState())
    private val _feedback = MutableSharedFlow<UiFeedback>(extraBufferCapacity = 1)
    val feedback = _feedback.asSharedFlow()

    val state = combine(
        getTransactions(),
        filters,
        actionState,
        walletRepository.observeAll()
    ) { transactions, currentFilters, action, wallets ->
        val walletsMap = wallets.associate { it.id to it.name }
        val walletsById = wallets.associateBy { it.id }
        val filtered = filterTransactions(transactions, currentFilters, getString)

        // Calculate summary
        var incomeCents = 0L
        var expenseCents = 0L
        for (tx in filtered) {
            when (tx.type) {
                TransactionType.INCOME -> incomeCents += tx.amount.amountInCents
                TransactionType.EXPENSE -> expenseCents += tx.amount.amountInCents
            }
        }

        // Group by date
        val tz = TimeZone.currentSystemDefault()
        val today = Clock.System.now().toLocalDateTime(tz).date
        val dayGroups = groupTransactionsByDay(filtered, tz, today, getString, getStringArray)
        val transactionsByDate = filtered.groupBy { tx ->
            tx.occurredAt.toLocalDateTime(tz).date
        }

        TransactionListUiState(
            transactions = filtered,
            dayGroups = dayGroups,
            query = currentFilters.query,
            isLoading = false,
            pendingUndoTransaction = action.pendingUndoTransaction,
            isCalendarView = currentFilters.isCalendarView,
            calendarYear = currentFilters.calendarYear,
            calendarMonth = currentFilters.calendarMonth,
            transactionsByDate = transactionsByDate,
            selectedWalletId = currentFilters.selectedWalletId,
            wallets = wallets,
            walletsMap = walletsMap,
            walletsById = walletsById,
            currentUserId = sharedWalletRepository?.currentUserId(),
            selectedDateRangePreset = currentFilters.dateRangePreset,
            customStartDate = currentFilters.customStartDate,
            customEndDate = currentFilters.customEndDate,
            selectedTransactionType = currentFilters.selectedType,
            isTransferOnly = currentFilters.isTransferOnly,
            selectedCategoryIds = currentFilters.selectedCategoryIds,
            totalIncome = Money(incomeCents),
            totalExpense = Money(expenseCents),
            netBalance = Money(incomeCents - expenseCents),
            transactionCount = filtered.size,
            isDateRangeSheetOpen = currentFilters.isDateRangeSheetOpen,
            isFilterSheetOpen = currentFilters.isFilterSheetOpen,
            isWalletPickerOpen = currentFilters.isWalletPickerOpen,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = TransactionListUiState(),
    )

    fun toggleViewMode() {
        filters.update { it.copy(isCalendarView = !it.isCalendarView) }
    }

    fun onPreviousMonth() {
        filters.update {
            val newMonth = if (it.calendarMonth == 1) 12 else it.calendarMonth - 1
            val newYear = if (it.calendarMonth == 1) it.calendarYear - 1 else it.calendarYear
            it.copy(calendarMonth = newMonth, calendarYear = newYear)
        }
    }

    fun onNextMonth() {
        filters.update {
            val newMonth = if (it.calendarMonth == 12) 1 else it.calendarMonth + 1
            val newYear = if (it.calendarMonth == 12) it.calendarYear + 1 else it.calendarYear
            it.copy(calendarMonth = newMonth, calendarYear = newYear)
        }
    }

    /** Về đúng tháng hiện tại — dùng cho chip "Hôm nay" của lịch gọn. */
    fun onGoToToday() {
        val today = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).date
        filters.update {
            it.copy(calendarYear = today.year, calendarMonth = today.month.ordinal + 1)
        }
    }

    fun onQueryChanged(query: String) {
        filters.update { it.copy(query = query) }
    }

    fun onCategorySelected(category: Category?) {
        filters.update {
            it.copy(
                selectedCategoryIds = if (category != null) setOf(category.id) else emptySet()
            )
        }
    }

    fun selectWallet(walletId: Long?) {
        filters.update { it.copy(selectedWalletId = walletId, isWalletPickerOpen = false) }
    }

    fun setDateRangePreset(preset: DateRangePreset, customStart: LocalDate? = null, customEnd: LocalDate? = null) {
        filters.update {
            it.copy(
                dateRangePreset = preset,
                customStartDate = customStart,
                customEndDate = customEnd,
                isDateRangeSheetOpen = false
            )
        }
    }

    fun applyFilters(
        type: TransactionType?,
        isTransferOnly: Boolean,
        categoryIds: Set<String>
    ) {
        filters.update {
            it.copy(
                selectedType = type,
                isTransferOnly = isTransferOnly,
                selectedCategoryIds = categoryIds,
                isFilterSheetOpen = false
            )
        }
    }

    fun resetFilters() {
        filters.update {
            it.copy(
                selectedType = null,
                isTransferOnly = false,
                selectedCategoryIds = emptySet()
            )
        }
    }

    fun openDateRangeSheet(isOpen: Boolean) {
        filters.update { it.copy(isDateRangeSheetOpen = isOpen) }
    }

    fun openFilterSheet(isOpen: Boolean) {
        filters.update { it.copy(isFilterSheetOpen = isOpen) }
    }

    fun openWalletPicker(isOpen: Boolean) {
        filters.update { it.copy(isWalletPickerOpen = isOpen) }
    }

    fun delete(transaction: Transaction) {
        viewModelScope.launch(ioDispatcher) {
            val result = ledgerOrigin.result { deleteTransaction(transaction.id).getOrThrow() }
            actionState.update {
                if (result.isSuccess) {
                    it.copy(pendingUndoTransaction = transaction.takeUnless { tx -> tx.isInternalTransfer })
                } else {
                    val message = getString(
                        if (result.exceptionOrNull() is ReconciledTransactionException) R.string.feedback_reconciliation_locked
                        else R.string.feedback_transaction_delete_failed
                    )
                    _feedback.tryEmit(UiFeedback(message, type = FeedbackType.Error))
                    it
                }
            }
            if (result.isSuccess && !transaction.isInternalTransfer) {
                _feedback.emit(
                    UiFeedback(
                        message = getString(R.string.transaction_deleted),
                        actionLabel = getString(R.string.feedback_undo),
                        type = FeedbackType.Success,
                        duration = FeedbackDuration.Long,
                        onAction = { undoDelete(transaction) }
                    )
                )
            } else if (result.isSuccess) {
                _feedback.emit(UiFeedback(getString(R.string.transaction_deleted), type = FeedbackType.Success))
            }
        }
    }

    private fun undoDelete(transaction: Transaction) {
        if (transaction.isInternalTransfer) return
        viewModelScope.launch(ioDispatcher) {
            val result = ledgerOrigin.result { addTransaction(transaction.copy(id = 0L)).getOrThrow() }
            actionState.update {
                if (result.isSuccess) {
                    _feedback.tryEmit(UiFeedback(getString(R.string.feedback_transaction_restored), type = FeedbackType.Success))
                    it.copy(pendingUndoTransaction = null)
                } else {
                    val message = getString(R.string.feedback_transaction_restore_failed)
                    _feedback.tryEmit(UiFeedback(message, type = FeedbackType.Error))
                    it
                }
            }
        }
    }
}

private data class TransactionListFilters(
    val query: String = "",
    val isCalendarView: Boolean = false,
    val calendarYear: Int = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).year,
    val calendarMonth: Int = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).month.ordinal + 1,
    val selectedWalletId: Long? = null,
    val dateRangePreset: DateRangePreset = DateRangePreset.ALL_TIME,
    val customStartDate: LocalDate? = null,
    val customEndDate: LocalDate? = null,
    val selectedType: TransactionType? = null,
    val isTransferOnly: Boolean = false,
    val selectedCategoryIds: Set<String> = emptySet(),
    val isDateRangeSheetOpen: Boolean = false,
    val isFilterSheetOpen: Boolean = false,
    val isWalletPickerOpen: Boolean = false,
)

private data class TransactionListActionState(
    val pendingUndoTransaction: Transaction? = null,
)

private fun filterTransactions(
    transactions: List<Transaction>,
    filters: TransactionListFilters,
    getString: (Int) -> String,
): List<Transaction> {
    val tz = TimeZone.currentSystemDefault()
    val today = Clock.System.now().toLocalDateTime(tz).date
    val normalizedQuery = filters.query.trim().lowercase()

    return transactions.filter { tx ->
        matchesFilters(tx, filters, normalizedQuery, tz, today, getString)
    }
}

private fun matchesFilters(
    tx: Transaction,
    filters: TransactionListFilters,
    normalizedQuery: String,
    tz: TimeZone,
    today: LocalDate,
    getString: (Int) -> String,
): Boolean {
    val walletOk = filters.selectedWalletId == null || tx.walletId == filters.selectedWalletId
    val categoryOk = filters.selectedCategoryIds.isEmpty() || tx.category.id in filters.selectedCategoryIds
    val typeOk = when {
        filters.isTransferOnly -> tx.isInternalTransfer
        filters.selectedType != null -> tx.type == filters.selectedType && !tx.isInternalTransfer
        else -> true
    }
    return walletOk &&
        categoryOk &&
        typeOk &&
        matchesQuery(tx, normalizedQuery, getString) &&
        matchesDateRange(tx.occurredAt.toLocalDateTime(tz).date, today, filters)
}

private fun matchesQuery(
    tx: Transaction,
    normalizedQuery: String,
    getString: (Int) -> String,
): Boolean {
    if (normalizedQuery.isBlank()) return true
    val locName = categoryNameRes(tx.category.id)?.let(getString) ?: tx.category.displayName
    return tx.note.lowercase().contains(normalizedQuery) ||
        tx.category.displayName.lowercase().contains(normalizedQuery) ||
        locName.lowercase().contains(normalizedQuery) ||
        (tx.amount.amountInCents / 100).toString().contains(normalizedQuery)
}

private fun matchesDateRange(
    txDate: LocalDate,
    today: LocalDate,
    filters: TransactionListFilters,
): Boolean = when (filters.dateRangePreset) {
    DateRangePreset.ALL_TIME -> true
    DateRangePreset.THIS_MONTH -> txDate.year == today.year && txDate.month.number == today.month.number
    DateRangePreset.LAST_MONTH -> {
        val lastMonth = if (today.month.number == 1) 12 else today.month.number - 1
        val lastMonthYear = if (today.month.number == 1) today.year - 1 else today.year
        txDate.year == lastMonthYear && txDate.month.number == lastMonth
    }
    DateRangePreset.LAST_30_DAYS -> (today.toEpochDays() - txDate.toEpochDays()) in 0..30
    DateRangePreset.LAST_3_MONTHS -> (today.toEpochDays() - txDate.toEpochDays()) in 0..90
    DateRangePreset.LAST_6_MONTHS -> (today.toEpochDays() - txDate.toEpochDays()) in 0..180
    DateRangePreset.THIS_YEAR -> txDate.year == today.year
    DateRangePreset.LAST_YEAR -> txDate.year == today.year - 1
    DateRangePreset.CUSTOM -> {
        val start = filters.customStartDate
        val end = filters.customEndDate
        start == null || end == null || txDate in start..end
    }
}

private fun groupTransactionsByDay(
    transactions: List<Transaction>,
    tz: TimeZone,
    today: LocalDate,
    getString: (Int) -> String,
    getStringArray: (Int) -> Array<String>,
): List<TransactionDayGroup> {
    val grouped = transactions
        .sortedByDescending { it.occurredAt }
        .groupBy { it.occurredAt.toLocalDateTime(tz).date }

    return grouped.map { (date, txs) ->
        var incomeCents = 0L
        var expenseCents = 0L
        for (tx in txs) {
            when (tx.type) {
                TransactionType.INCOME -> incomeCents += tx.amount.amountInCents
                TransactionType.EXPENSE -> expenseCents += tx.amount.amountInCents
            }
        }

        val dayOfWeekStr = when (date.dayOfWeek) {
            DayOfWeek.MONDAY -> getString(R.string.day_monday)
            DayOfWeek.TUESDAY -> getString(R.string.day_tuesday)
            DayOfWeek.WEDNESDAY -> getString(R.string.day_wednesday)
            DayOfWeek.THURSDAY -> getString(R.string.day_thursday)
            DayOfWeek.FRIDAY -> getString(R.string.day_friday)
            DayOfWeek.SATURDAY -> getString(R.string.day_saturday)
            DayOfWeek.SUNDAY -> getString(R.string.day_sunday)
        }

        val todayFormat = getString(R.string.date_today_format)
        val monthLabel = getStringArray(R.array.months_short).getOrNull(date.month.number - 1)
            ?: if (todayFormat.contains("%2\$s") || todayFormat.contains("%s")) {
                date.month.number.toString()
            } else {
                null
            }
        val headerText = TransactionDateHeaderFormatter.format(
            target = date,
            today = today,
            todayFormat = todayFormat,
            yesterdayFormat = getString(R.string.date_yesterday_format),
            otherFormat = getString(R.string.date_other_format),
            dayOfWeek = dayOfWeekStr,
            monthLabel = monthLabel,
        )

        TransactionDayGroup(
            date = date,
            headerText = headerText,
            totalIncome = Money(incomeCents),
            totalExpense = Money(expenseCents),
            transactions = txs
        )
    }
}
