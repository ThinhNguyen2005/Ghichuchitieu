package com.notepay.feature.home

import com.notepay.domain.model.ReconciledTransactionException
import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.notepay.R
import com.notepay.ai.LegacyAiModelCleaner
import com.notepay.core.designsystem.feedback.FeedbackDuration
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.core.platform.widget.WidgetUpdateHelper
import com.notepay.data.datastore.AppSettingsDataStore
import com.notepay.data.local.LedgerAuthority
import com.notepay.domain.model.StaleLedgerDraftException
import com.notepay.domain.analytics.HomeSmartTipGenerator
import com.notepay.domain.analytics.SmartTipInput
import com.notepay.domain.analytics.SmartTipItem
import com.notepay.domain.analytics.SmartTipWalletSnapshot
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.Wallet
import com.notepay.domain.money.Money
import com.notepay.domain.repository.SharedWalletRepository
import com.notepay.domain.repository.SubscriptionRepository
import com.notepay.domain.repository.TransactionRepository
import com.notepay.domain.repository.WalletRepository
import com.notepay.domain.usecase.AddTransactionUseCase
import com.notepay.domain.usecase.DeleteTransactionUseCase
import com.notepay.domain.usecase.GetMonthlySummaryUseCase
import com.notepay.domain.util.StreakTrackerHelper
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import javax.inject.Inject
import kotlin.time.Clock

/** Số giao dịch gần đây tối đa hiển thị trên Home; giao diện tự gom theo ngày. */
private const val MaxRecentTransactions = 30

@HiltViewModel
@Suppress("LongParameterList")
class HomeViewModel internal constructor(
    private val walletRepo: WalletRepository,
    private val transactionRepo: TransactionRepository,
    private val deleteTransactionUseCase: DeleteTransactionUseCase,
    private val getMonthlySummary: GetMonthlySummaryUseCase,
    private val appSettingsDataStore: AppSettingsDataStore,
    private val subscriptionRepository: SubscriptionRepository,
    private val legacyModelCleaner: LegacyAiModelCleaner,
    private val context: Context,
    private val sharedWalletRepository: SharedWalletRepository? = null,
    private val addTransactionUseCase: AddTransactionUseCase? = null,
    private val ledgerAuthority: LedgerAuthority? = null,
) : ViewModel() {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        walletRepo: WalletRepository,
        transactionRepo: TransactionRepository,
        deleteTransactionUseCase: DeleteTransactionUseCase,
        getMonthlySummary: GetMonthlySummaryUseCase,
        appSettingsDataStore: AppSettingsDataStore,
        subscriptionRepository: SubscriptionRepository,
        legacyModelCleaner: LegacyAiModelCleaner,
        sharedWalletRepository: SharedWalletRepository,
        addTransactionUseCase: AddTransactionUseCase,
        ledgerAuthority: LedgerAuthority,
    ) : this(walletRepo, transactionRepo, deleteTransactionUseCase, getMonthlySummary, appSettingsDataStore,
        subscriptionRepository, legacyModelCleaner, context, sharedWalletRepository, addTransactionUseCase, ledgerAuthority)


    private val _feedback = MutableSharedFlow<UiFeedback>(extraBufferCapacity = 1)
    val feedback = _feedback.asSharedFlow()

    /** Capture the displayed snapshot's permit at dialog creation, not confirmation. */
    internal fun prepareDeleteTransaction(transaction: Transaction, permit: LedgerAuthority.Permit?): HomeDeleteRequest? {
        if (!isCurrent(permit)) {
            emitStale()
            return null
        }
        return HomeDeleteRequest(transaction.id, transaction, permit)
    }

    internal fun deleteTransaction(transactionId: Long) {
        val current = state.value
        // Existing non-Android view-model tests can use the isolated constructor.
        // Production UI always passes the stamped dialog request below.
        val snapshot = current.recentTransactions.firstOrNull { it.id == transactionId }
        deleteTransaction(HomeDeleteRequest(transactionId, snapshot, current.ledgerPermit))
    }

    internal fun deleteTransaction(request: HomeDeleteRequest) {
        if (!isCurrent(request.permit)) { emitStale(); return }
        viewModelScope.launch {
            try {
                val snapshot = withOrigin(request.permit) {
                    val actual = transactionRepo.getById(request.transactionId)
                    if (request.transaction != null && actual != request.transaction) throw StaleLedgerDraftException()
                    deleteTransactionUseCase(request.transactionId).getOrThrow()
                    request.transaction ?: actual
                }
                if (!isCurrent(request.permit)) return@launch
                val undoable = snapshot?.takeUnless { it.isInternalTransfer }
                val canUndo = undoable != null && addTransactionUseCase != null
                _feedback.emit(
                    UiFeedback(
                        message = context.getString(R.string.transaction_deleted),
                        actionLabel = if (canUndo) context.getString(R.string.feedback_undo) else null,
                        type = FeedbackType.Success,
                        duration = if (canUndo) FeedbackDuration.Long else FeedbackDuration.Short,
                        onAction = if (canUndo) { { undoDeleteTransaction(undoable, request.permit) } } else null,
                    ),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: StaleLedgerDraftException) {
                emitStale()
            } catch (_: ReconciledTransactionException) {
                _feedback.emit(UiFeedback(context.getString(R.string.feedback_reconciliation_locked), type = FeedbackType.Error))
            } catch (_: Exception) {
                if (isCurrent(request.permit)) emitDeleteTransactionFailed(request) else emitStale()
            }
        }
    }

    private fun undoDeleteTransaction(transaction: Transaction, permit: LedgerAuthority.Permit?) {
        val addUseCase = addTransactionUseCase ?: return
        if (transaction.isInternalTransfer) return
        if (!isCurrent(permit)) { emitStale(); return }
        viewModelScope.launch {
            try {
                withOrigin(permit) { addUseCase(transaction.copy(id = 0L)).getOrThrow() }
                if (isCurrent(permit)) _feedback.emit(
                    UiFeedback(context.getString(R.string.feedback_transaction_restored), type = FeedbackType.Success),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: StaleLedgerDraftException) {
                emitStale()
            } catch (_: Exception) {
                if (isCurrent(permit)) emitRestoreTransactionFailed(transaction, permit) else emitStale()
            }
        }
    }

    private fun isCurrent(permit: LedgerAuthority.Permit?): Boolean =
        ledgerAuthority == null || permit != null && ledgerAuthority.permit.value === permit

    private suspend fun <T> withOrigin(permit: LedgerAuthority.Permit?, action: suspend () -> T): T =
        if (ledgerAuthority == null) action()
        else ledgerAuthority.withOrigin(permit ?: throw StaleLedgerDraftException(), action)

    private fun emitStale() {
        _feedback.tryEmit(UiFeedback(context.getString(R.string.ledger_action_stale), type = FeedbackType.Error))
    }

    private fun emitDeleteTransactionFailed(request: HomeDeleteRequest) {
        _feedback.tryEmit(UiFeedback(
            message = context.getString(R.string.feedback_transaction_delete_failed),
            actionLabel = context.getString(R.string.action_retry), type = FeedbackType.Error,
            duration = FeedbackDuration.Long, onAction = { deleteTransaction(request) },
        ))
    }

    private fun emitRestoreTransactionFailed(transaction: Transaction, permit: LedgerAuthority.Permit?) {
        _feedback.tryEmit(UiFeedback(
            message = context.getString(R.string.feedback_transaction_restore_failed),
            actionLabel = context.getString(R.string.action_retry), type = FeedbackType.Error,
            duration = FeedbackDuration.Long, onAction = { undoDeleteTransaction(transaction, permit) },
        ))
    }

    init {
        viewModelScope.launch {
            legacyModelCleaner.cleanLegacyModels()
        }
    }

    private fun currentLocalDateTime(): LocalDateTime =
        Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())

    private val _selectedMonth = MutableStateFlow(
        currentLocalDateTime().let { it.year to it.month.number }
    )

    fun dismissSmartInsights() {
        viewModelScope.launch {
            appSettingsDataStore.setHomeSmartTipsDismissed(true)
        }
    }

    fun nextSmartTip() {
        viewModelScope.launch {
            appSettingsDataStore.incrementHomeSmartTipRotation()
        }
    }

    fun toggleBalanceHidden() {
        viewModelScope.launch {
            val hide = !state.value.isBalanceHidden
            appSettingsDataStore.setHomeBalanceHidden(hide)
            try {
                WidgetUpdateHelper.notifyPrivacyChanged(context, hidden = hide)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Keep privacy toggle resilient if launcher widget service is unavailable.
            }
        }
    }

    private data class HomeFilterState(
        val monthPair: Pair<Int, Int>,
        val primaryWalletId: Long?,
    )

    private data class HomePrefsState(
        val isSmartTipsDismissed: Boolean,
        val smartTipRotation: Int,
        val backgroundPresetId: String,
        val customBackgroundPath: String?,
        val backgroundBlurEnabled: Boolean,
        val isBalanceHidden: Boolean,
    )

    private data class HomeDataSnapshot(
        val baseState: HomeUiState,
        val smartTipPool: List<SmartTipItem>,
        val epochDay: Long,
    )

    private val homePrefsFlow = combine(
        combine(
            appSettingsDataStore.homeSmartTipsDismissed,
            appSettingsDataStore.homeSmartTipRotation,
            appSettingsDataStore.homeBackgroundPreset,
        ) { dismissed, rotation, presetId ->
            Triple(dismissed, rotation, presetId)
        },
        combine(
            appSettingsDataStore.homeBackgroundImagePath,
            appSettingsDataStore.homeBackgroundBlurEnabled,
            appSettingsDataStore.homeBalanceHidden,
        ) { imagePath, blurEnabled, balanceHidden ->
            Triple(imagePath, blurEnabled, balanceHidden)
        },
    ) { (dismissed, rotation, presetId), (imagePath, blurEnabled, balanceHidden) ->
        HomePrefsState(
            isSmartTipsDismissed = dismissed,
            smartTipRotation = rotation,
            backgroundPresetId = presetId,
            customBackgroundPath = imagePath,
            backgroundBlurEnabled = blurEnabled,
            isBalanceHidden = balanceHidden,
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val rawHomeDataFlow = combine(
        _selectedMonth,
        walletRepo.observeAll(),
        walletRepo.observeActive(),
    ) { monthPair, wallets, activeWallet ->
        val primaryWallet = activeWallet ?: wallets.firstOrNull()
        HomeFilterState(monthPair, primaryWallet?.id)
    }.distinctUntilChanged().flatMapLatest { filter ->
        val (year, month) = filter.monthPair
        val zone = TimeZone.currentSystemDefault()
        val firstDate = LocalDate(year, month, 1)
        val nextMonth = if (month == 12) LocalDate(year + 1, 1, 1) else LocalDate(year, month + 1, 1)
        val startMillis = LocalDateTime(firstDate.year, firstDate.month.number, firstDate.day, 0, 0)
            .toInstant(zone).toEpochMilliseconds()
        val endMillis = LocalDateTime(nextMonth.year, nextMonth.month.number, nextMonth.day, 0, 0)
            .toInstant(zone).toEpochMilliseconds() - 1

        val walletsSummaryFlow = combine(
            walletRepo.observeAll(),
            transactionRepo.observeWalletStats(startMillis, endMillis)
        ) { wallets, stats ->
            val statsMap = stats.associateBy { it.walletId }
            wallets.map { wallet ->
                val stat = statsMap[wallet.id]
                val totalInc = stat?.allTimeIncome ?: Money.ZERO
                val totalExp = stat?.allTimeExpense ?: Money.ZERO
                WalletSummary(
                    wallet = wallet,
                    balance = wallet.initialBalance + totalInc - totalExp,
                    monthlyIncome = stat?.currentMonthIncome ?: Money.ZERO,
                    monthlyExpense = stat?.currentMonthExpense ?: Money.ZERO,
                )
            }
        }

        combine(
            getMonthlySummary(year, month, filter.primaryWalletId),
            walletsSummaryFlow,
            subscriptionRepository.observeAll(),
            transactionRepo.observeAllCreatedDates(),
        ) { summary, walletsSummary, subscriptions, createdDates ->
            buildHomeDataSnapshot(
                primaryWalletId = filter.primaryWalletId,
                summary = summary,
                walletsSummary = walletsSummary,
                subscriptions = subscriptions,
                createdDates = createdDates,
            )
        }
    }

    private fun closedSnapshot() = HomeDataSnapshot(HomeUiState(), emptyList(), 0L)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val homeDataFlow = ledgerAuthority?.permit?.flatMapLatest { permit ->
        if (permit == null) flowOf(closedSnapshot())
        else rawHomeDataFlow.map { snapshot ->
            if (isCurrent(permit)) snapshot.copy(baseState = snapshot.baseState.copy(ledgerPermit = permit))
            else closedSnapshot()
        }.onStart { emit(closedSnapshot()) }
    } ?: rawHomeDataFlow

    val state = combine(homeDataFlow, homePrefsFlow) { snapshot, prefs ->
        if (ledgerAuthority != null && !isCurrent(snapshot.baseState.ledgerPermit)) return@combine HomeUiState()
        val (_, selectedTipIndex) = HomeSmartTipGenerator.selectTip(
            pool = snapshot.smartTipPool,
            epochDay = snapshot.epochDay,
            rotationOffset = prefs.smartTipRotation,
        )
        val rawPreset = HomeBackgroundPreset.fromId(prefs.backgroundPresetId)
        val resolvedPreset = if (rawPreset == HomeBackgroundPreset.CUSTOM && prefs.customBackgroundPath.isNullOrBlank()) {
            HomeBackgroundPreset.WARM_SILK
        } else {
            rawPreset
        }
        snapshot.baseState.copy(
            isSmartInsightsDismissed = prefs.isSmartTipsDismissed,
            smartTips = snapshot.smartTipPool.toImmutableList(),
            activeSmartTipIndex = selectedTipIndex,
            backgroundPreset = resolvedPreset,
            customBackgroundPath = prefs.customBackgroundPath,
            backgroundBlurEnabled = prefs.backgroundBlurEnabled,
            isBalanceHidden = prefs.isBalanceHidden,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = HomeUiState(),
    )

    private fun buildHomeDataSnapshot(
        primaryWalletId: Long?,
        summary: GetMonthlySummaryUseCase.Summary,
        walletsSummary: List<WalletSummary>,
        subscriptions: List<com.notepay.domain.model.Subscription>,
        createdDates: List<kotlin.time.Instant>,
    ): HomeDataSnapshot {
        val today = currentLocalDateTime()
        val wallets = walletsSummary.map { it.wallet }
        val primaryWallet = primaryWalletId?.let { id -> wallets.find { it.id == id } }
            ?: wallets.find { it.isActive }
            ?: wallets.firstOrNull()
        val validPrimaryId = primaryWallet?.id

        val now = Clock.System.now()
        val dueCount = subscriptions.count { sub ->
            sub.isActive && (sub.nextDueDate - now).inWholeDays <= sub.remindDaysBefore.toLong()
        }

        val streak = StreakTrackerHelper.calculateStreak(
            transactionInstants = createdDates,
            today = today.date,
        )

        val projection = computeBudgetProjection(
            budgetLimit = primaryWallet?.budgetLimit,
            totalExpense = summary.totalExpense,
            today = today,
        )

        val activeSummary = validPrimaryId?.let { id -> walletsSummary.find { it.wallet.id == id } }
        val epochDay = today.date.toEpochDays()
        val tipPool = HomeSmartTipGenerator.generatePool(
            SmartTipInput(
                transactions = summary.transactions,
                wallets = walletsSummary.map { ws ->
                    SmartTipWalletSnapshot(
                        name = ws.wallet.name,
                        balance = ws.balance,
                        budgetLimit = ws.wallet.budgetLimit,
                    )
                },
                streakDays = streak,
                dueRemindersCount = dueCount,
                epochDay = epochDay,
            )
        )

        val baseState = HomeUiState(
            selectedWalletId = validPrimaryId,
            activeWallet = primaryWallet,
            wallets = wallets.toImmutableList(),
            walletsSummary = walletsSummary.toImmutableList(),
            currentBalance = activeSummary?.balance ?: Money.ZERO,
            monthlyIncome = activeSummary?.monthlyIncome ?: Money.ZERO,
            monthlyExpense = activeSummary?.monthlyExpense ?: Money.ZERO,
            recentTransactions = summary.transactions.take(MaxRecentTransactions).toImmutableList(),
            monthLabel = context.getString(
                R.string.home_month_label_format,
                summary.month,
                summary.year,
            ),
            selectedMonth = summary.month,
            selectedYear = summary.year,
            isLoading = false,
            budgetProjection = projection,
            dueRemindersCount = dueCount,
            streakDays = streak,
            currentUserId = sharedWalletRepository?.currentUserId(),
        )

        return HomeDataSnapshot(
            baseState = baseState,
            smartTipPool = tipPool,
            epochDay = epochDay,
        )
    }

    private fun computeBudgetProjection(
        budgetLimit: Money?,
        totalExpense: Money,
        today: LocalDateTime,
    ): BudgetProjection? {
        if (budgetLimit == null || budgetLimit.amountInCents <= 0L) return null
        val spentCents = totalExpense.amountInCents
        val limitCents = budgetLimit.amountInCents
        val currentDay = today.day.coerceIn(1, 31)
        val todayMonthStart = LocalDate(today.year, today.month.number, 1)
        val daysInMonth = (todayMonthStart.plus(1, DateTimeUnit.MONTH).toEpochDays() -
            todayMonthStart.toEpochDays()).toInt()

        val dailyAverageCents = spentCents.toFloat() / currentDay
        val projectedSpendCents = dailyAverageCents * daysInMonth
        val spentPercentage = (spentCents.toFloat() / limitCents).coerceIn(0f, 1f)
        val isProjectedToExceed = projectedSpendCents > limitCents

        val exhaustionDateLabel = if (isProjectedToExceed && dailyAverageCents > 0) {
            val exhaustionDay = (limitCents / dailyAverageCents).toInt().coerceIn(1, daysInMonth)
            "%02d/%02d".format(exhaustionDay, today.month.number)
        } else {
            null
        }

        val remainingBudget = limitCents - spentCents
        val remainingDays = daysInMonth - currentDay
        val safeDailyLimitCents = if (remainingBudget > 0 && remainingDays > 0) {
            remainingBudget / remainingDays
        } else {
            0L
        }

        return BudgetProjection(
            dailyAverage = Money(dailyAverageCents.toLong()),
            projectedSpend = Money(projectedSpendCents.toLong()),
            isProjectedToExceed = isProjectedToExceed,
            exhaustionDateLabel = exhaustionDateLabel,
            safeDailyLimit = Money(safeDailyLimitCents),
            spentPercentage = spentPercentage,
            spentThisWallet = totalExpense,
        )
    }

    val hapticFeedbackEnabled = appSettingsDataStore.hapticFeedbackEnabled.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = true,
    )
}

internal data class HomeDeleteRequest(val transactionId: Long, val transaction: Transaction?, val permit: LedgerAuthority.Permit?)
