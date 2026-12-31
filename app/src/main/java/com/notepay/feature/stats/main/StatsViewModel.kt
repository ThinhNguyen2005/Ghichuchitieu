package com.notepay.feature.stats.main

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.notepay.ai.OnDeviceBudgetAdvisor
import com.notepay.data.local.LedgerAuthority
import com.notepay.core.common.suspendRunCatching
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.core.designsystem.util.localizedName
import com.notepay.data.datastore.AdvisorFeedbackStore
import com.notepay.data.remote.CurrencyRateRepository
import com.notepay.domain.analytics.AdvisorAvailability
import com.notepay.domain.analytics.CategoryExpenseShare
import com.notepay.domain.analytics.LongTermTrendAnalyzer
import com.notepay.domain.analytics.SpendingForecastEngine
import com.notepay.domain.analytics.StatsAdviceInput
import com.notepay.domain.analytics.StatsInsightsCalculator
import com.notepay.domain.analytics.StatsPeriod
import com.notepay.domain.analytics.StatsRange
import com.notepay.domain.analytics.StatsSnapshotCalculator
import com.notepay.domain.analytics.StatsSnapshotInput
import com.notepay.domain.analytics.StatsSummaryCalculator
import com.notepay.domain.analytics.customPeriod
import com.notepay.domain.analytics.periodFor
import com.notepay.domain.analytics.shift
import com.notepay.domain.model.Category
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.money.Money
import com.notepay.domain.repository.SubscriptionRepository
import com.notepay.domain.repository.TransactionRepository
import com.notepay.domain.repository.WalletRepository
import com.notepay.domain.usecase.DetectSubscriptionUseCase
import com.notepay.feature.stats.main.component.StatsInsightsUiMapper
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import kotlinx.datetime.number
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import java.math.BigDecimal
import javax.inject.Inject
import kotlin.time.Clock

/**
 * Trạng thái màn hình Thống kê.
 *
 * Toàn bộ số liệu tiền tệ được tính bởi [StatsSnapshotCalculator] và các calculator trong
 * `domain/analytics`; ViewModel chỉ ánh xạ chúng sang [StatsUiState] và điều phối sự kiện.
 * `Context` chỉ dùng để tra chuỗi đa ngôn ngữ (tên danh mục cho trợ lý AI), không dùng cho
 * phép tính hay lưu trữ.
 */
@HiltViewModel
class StatsViewModel internal constructor(
    private val currencyRateRepository: CurrencyRateRepository? = null,
    private val transactionRepo: TransactionRepository,
    private val walletRepo: WalletRepository,
    private val subscriptionRepo: SubscriptionRepository,
    private val advisorFeedbackStore: AdvisorFeedbackStore,
    @param:ApplicationContext private val context: Context,
    budgetAdvisor: OnDeviceBudgetAdvisor,
    savedStateHandle: SavedStateHandle = SavedStateHandle(),
    private val clock: Clock = Clock.System,
    private val ledgerAuthority: LedgerAuthority? = null,
) : ViewModel() {

    @Inject
    constructor(
        transactionRepo: TransactionRepository,
        walletRepo: WalletRepository,
        subscriptionRepo: SubscriptionRepository,
        advisorFeedbackStore: AdvisorFeedbackStore,
        @ApplicationContext context: Context,
        budgetAdvisor: OnDeviceBudgetAdvisor,
        savedStateHandle: SavedStateHandle,
        currencyRateRepository: CurrencyRateRepository,
        ledgerAuthority: LedgerAuthority,
    ) : this(currencyRateRepository, transactionRepo, walletRepo, subscriptionRepo, advisorFeedbackStore, context, budgetAdvisor, savedStateHandle, Clock.System, ledgerAuthority)

    private val advisorOrigin = StatsAdvisorOrigin(ledgerAuthority)
    private val zone = TimeZone.currentSystemDefault()
    private val today: LocalDate
        get() = clock.now().toLocalDateTime(zone).date
    private var lastKnownToday: LocalDate = today
    private val refreshTrigger = MutableStateFlow(0)

    private val initialPeriod = periodFor(LocalDate(lastKnownToday.year, lastKnownToday.month.number, 1), StatsRange.MONTH)
    private val _periodSelection = MutableStateFlow(PeriodSelection(period = initialPeriod))
    val currentPeriod: StateFlow<StatsPeriod> = _periodSelection
        .map { it.period }
        .stateIn(viewModelScope, SharingStarted.Eagerly, initialPeriod)
    val selectedCategory: StateFlow<Category?> = _periodSelection
        .map { it.selectedCategory }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _selectedTab = MutableStateFlow(0)
    val selectedTab: StateFlow<Int> = _selectedTab.asStateFlow()

    private val _feedback = MutableSharedFlow<UiFeedback>(extraBufferCapacity = 1)
    val feedback = _feedback.asSharedFlow()

    private val _trendWindow = MutableStateFlow(TrendWindow.SIX_MONTHS)
    private val _vndRates = MutableStateFlow<Map<String, BigDecimal>?>(
        currencyRateRepository?.readCachedSnapshot()?.rates,
    )

    private val filterState = combine(
        _periodSelection.map { it.period }.distinctUntilChanged(),
        _trendWindow,
        _vndRates,
        refreshTrigger,
    ) { period, window, vndRates, _ ->
        FilterState(period, window, vndRates, today)
    }.distinctUntilChanged()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val observedTransactions: Flow<StatsQuerySnapshot> = filterState
        .map { computeStatsQueryRange(it.period, it.today, zone) }
        .distinctUntilChanged()
        .flatMapLatest { range ->
            val rows = if (range == null) transactionRepo.observeAll() else transactionRepo.observeByRange(range.first, range.second)
            rows.map { StatsQuerySnapshot(range, it) }
                .onStart { emit(StatsQuerySnapshot(range, transactions = null)) }
        }

    private val longTermTrendAnalyzer = LongTermTrendAnalyzer()
    private val advisorLock = Any()
    private val advisorController = StatsAdvisorController(
        scope = viewModelScope,
        context = context,
        budgetAdvisor = budgetAdvisor,
        origin = advisorOrigin,
        currentPeriod = { _periodSelection.value.period },
        currentToday = { today },
        emitFeedback = { _feedback.tryEmit(it) },
        lock = advisorLock,
    )

    init {
        viewModelScope.launch { refreshAdvisorAvailability() }
        currencyRateRepository?.let { repo ->
            viewModelScope.launch {
                suspendRunCatching { repo.getVndRates() }.getOrNull()?.rates?.let { _vndRates.value = it }
            }
        }
    }

    fun refreshDateAnchor() {
        val previousToday = lastKnownToday
        val updatedToday = today
        if (updatedToday != previousToday) {
            advisorController.updateRequest(null)
            lastKnownToday = updatedToday
            val current = _periodSelection.value.period
            val wasViewingPreviousMonth = current.range == StatsRange.MONTH && current.contains(previousToday)
            if (wasViewingPreviousMonth && !current.contains(updatedToday)) {
                setPeriodSelection(periodFor(LocalDate(updatedToday.year, updatedToday.month.number, 1), StatsRange.MONTH))
            }
        }
        refreshTrigger.update { it + 1 }
    }

    fun sendAdviceFeedback(adviceId: String, score: Int) {
        viewModelScope.launch {
            advisorFeedbackStore.setFeedback(adviceId, score)
        }
    }

    private val baseState: StateFlow<StatsUiState> = combine(
        observedTransactions,
        walletRepo.observeAll(),
        subscriptionRepo.observeAll(),
        advisorFeedbackStore.feedbacks,
        filterState,
    ) { querySnapshot, wallets, subscriptions, feedbacks, filters ->
        val period = filters.period
        val currentToday = filters.today
        // A period and its query result must belong to the same range. Until a
        // wider query emits, never report old partial totals under the new label.
        if (querySnapshot.range != computeStatsQueryRange(period, currentToday, zone) ||
            querySnapshot.transactions == null
        ) {
            advisorController.updateRequest(null)
            return@combine StatsUiState(currentPeriod = period, trendWindow = filters.trendWindow)
        }
        val allTransactions = querySnapshot.transactions
        val activeWallet = wallets.find { it.isActive } ?: wallets.firstOrNull()
        val resolvedWalletId: Long? = activeWallet?.id
        val walletCurrencyById = wallets.associate { it.id to it.currencyCode }
        val vndRates = filters.vndRates

        // 1. Số liệu gốc: lọc theo kỳ + ví, so sánh kỳ trước, hạn mức, chi tiêu hôm nay.
        val snapshot = StatsSnapshotCalculator.snapshot(
            StatsSnapshotInput(
                transactions = allTransactions,
                wallets = wallets,
                period = period,
                selectedWalletId = resolvedWalletId,
                trendWindowMonths = filters.trendWindow.months,
                today = currentToday,
                zone = zone,
                walletCurrencyById = walletCurrencyById,
                vndRates = vndRates,
            ),
        )
        val limitInCents = snapshot.budgetLimitInCents

        // 2. Tổng thu/chi và cơ cấu danh mục của kỳ đang xem.
        val summary = StatsSummaryCalculator.summarize(snapshot.filteredTransactions)
        val income = Money(summary.totalIncomeInCents)
        val expense = Money(summary.totalExpenseInCents)
        val breakdown = summary.expenseBreakdown.map { item ->
            CategoryBreakdownItem(
                category = item.category,
                amount = Money(item.amountInCents),
                percentage = item.share,
            )
        }
        val incomeBreakdown = summary.incomeBreakdown.map { item ->
            CategoryBreakdownItem(
                category = item.category,
                amount = Money(item.amountInCents),
                percentage = item.share,
            )
        }

        // 3. Dự báo chi tiêu cuối tháng.
        val prediction = if (snapshot.isViewingCurrentMonth) {
            SpendingForecastEngine.forecast(
                expenses = snapshot.dailyExpenses,
                today = currentToday,
                daysInMonth = snapshot.daysInMonth,
                budgetLimitInCents = limitInCents,
            )
        } else {
            null
        }
        val forecast = prediction?.let { value ->
            StatsInsightsUiMapper.mapPrediction(
                prediction = value,
                limitInCents = limitInCents,
                overBudgetProbabilityPercent = value.overBudgetProbability
                    ?.let { (it * 100).toInt() },
            )
        }

        // 4. Hạn mức chi tiêu linh hoạt cho riêng hôm nay.
        val dynamicDailyBudget = if (limitInCents != null && limitInCents > 0L && snapshot.isViewingCurrentMonth) {
            StatsInsightsUiMapper.mapDynamicDailyBudget(
                StatsInsightsCalculator.computeDynamicDailyBudget(
                    limitInCents = limitInCents,
                    spentExceptTodayInCents =
                        (snapshot.currentMonthExpenseInCents - snapshot.spentTodayInCents).coerceAtLeast(0L),
                    spentTodayInCents = snapshot.spentTodayInCents,
                    remainingDays = snapshot.remainingDays,
                    daysInMonth = snapshot.daysInMonth,
                    currentDay = snapshot.currentDay,
                    currentMonthExpenseInCents = snapshot.currentMonthExpenseInCents,
                ),
            )
        } else {
            null
        }

        // 5. Phát hiện khoản chi định kỳ chưa được đăng ký.
        val detectedSubscriptions = if (snapshot.isViewingCurrentMonth) {
            val localWalletIds=wallets.filter { !it.isShared && it.remoteId==null }.map { it.id }.toSet()
            DetectSubscriptionUseCase(
                transactions = allTransactions.filter { it.walletId in localWalletIds },
                activeSubscriptionNames = subscriptions.filter { it.isActive }.map { it.name },
                displayNameOf = { category -> category.localizedName(context) },
                zone = zone,
            ).map { candidate ->
                DetectedSubscription(
                    name = candidate.name,
                    amount = Money(candidate.amountInCents),
                    category = candidate.category,
                    repeatMonths = candidate.repeatMonths,
                    possibleNextDueDate = candidate.nextDueEpochMs,
                )
            }
        } else {
            emptyList()
        }

        // 6. Bộ luật gợi ý tài chính.
        val aiAdvices = if (snapshot.isViewingCurrentMonth) {
            StatsInsightsUiMapper.mapAdviceSignals(
                StatsInsightsCalculator.computeAdvices(
                    StatsAdviceInput(
                        categoryShares = breakdown.map {
                            CategoryExpenseShare(
                                categoryId = it.category.id,
                                amountInCents = it.amount.amountInCents,
                                share = it.percentage,
                            )
                        },
                        expenseInCents = expense.amountInCents,
                        incomeInCents = income.amountInCents,
                        subscriptions = subscriptions,
                        currentMonthExpenseInCents = snapshot.currentMonthExpenseInCents,
                        spentTodayInCents = snapshot.spentTodayInCents,
                        currentDay = snapshot.currentDay,
                        daysInMonth = snapshot.daysInMonth,
                        remainingDays = snapshot.remainingDays,
                        limitInCents = limitInCents,
                        previousMonthDailyAverageInCents = null,
                        feedbacks = feedbacks,
                        now = clock.now(),
                    ),
                ),
            )
        } else {
            emptyList()
        }

        // 7. Ghi lại đầu vào trợ lý AI; đổi dữ liệu thì kết quả cũ không còn giá trị.
        advisorController.updateRequest(
            prediction?.let { value ->
                AdvisorRequest(
                    period = period,
                    anchorToday = currentToday,
                    prediction = value,
                    budgetLimitInCents = limitInCents,
                    incomeInCents = income.amountInCents,
                    categoryShares = breakdown.map {
                        AdvisorRequest.CategoryShare(
                            category = it.category,
                            amountInCents = it.amount.amountInCents,
                            share = it.percentage,
                        )
                    },
                )
            },
        )

        // 8. Biểu đồ xu hướng dùng cùng bộ lọc ví với phần còn lại của màn hình.
        val recentMonths = snapshot.trendMonths.map { month ->
            MonthlyTrendPoint(
                year = month.year,
                month = month.month,
                expense = Money(month.expenseInCents),
                income = Money(month.incomeInCents),
            )
        }

        // 9. Biểu đồ cột theo kỳ dưới biểu đồ tròn phân bổ.
        val periodExpenseBars = buildPeriodBarPoints(
            transactions = snapshot.filteredTransactions,
            type = TransactionType.EXPENSE,
            period = period,
            selectedCategory = null,
            currentToday = currentToday,
            zone = zone,
        )
        val periodIncomeBars = buildPeriodBarPoints(
            transactions = snapshot.filteredTransactions,
            type = TransactionType.INCOME,
            period = period,
            selectedCategory = null,
            currentToday = currentToday,
            zone = zone,
        )

        val periodStart = period.start
        val trendAnchor = if (periodStart == null || period.contains(currentToday)) currentToday else periodStart
        val longTermTrend = longTermTrendAnalyzer.analyze(
            transactions = allTransactions,
            wallets = wallets,
            selectedWalletId = resolvedWalletId,
            anchorDate = trendAnchor,
            zone = zone,
            walletCurrencyById = walletCurrencyById,
            vndRates = vndRates,
        )

        StatsUiState(
            totalIncome = income,
            totalExpense = expense,
            balance = income - expense,
            previousExpense = snapshot.previousExpenseInCents?.let(::Money),
            previousIncome = snapshot.previousIncomeInCents?.let(::Money),
            currentPeriod = period,
            breakdown = breakdown,
            incomeBreakdown = incomeBreakdown,
            periodExpenseBars = periodExpenseBars,
            periodIncomeBars = periodIncomeBars,
            recentMonths = recentMonths,
            trendWindow = filters.trendWindow,
            isLoading = false,
            isCurrentMonth = snapshot.isViewingCurrentMonth,
            isLatestPeriod = period.contains(currentToday),
            selectedCategory = null,
            transactions = snapshot.filteredTransactions,
            hasAnyTransactions = allTransactions.isNotEmpty(),
            wallets = wallets,
            selectedWallet = wallets.find { it.id == resolvedWalletId },
            dateRangeLabel = StatsChartMetricsBuilder.rangeLabel(period = period, today = currentToday, zone = zone),
            budgetLimit = limitInCents?.let(::Money),
            budgetSpent = Money(snapshot.currentMonthExpenseInCents),
            budgetPercentage = snapshot.budgetUsedRatio,
            spendingForecast = forecast,
            dynamicDailyBudget = dynamicDailyBudget,
            aiAdvices = aiAdvices,
            detectedSubscriptions = detectedSubscriptions,
            longTermTrend = longTermTrend,
        )
    }
        .flowOn(Dispatchers.Default)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = StatsUiState(),
        )

    val state: StateFlow<StatsUiState> = combine(
        baseState,
        advisorController.state,
        _periodSelection,
    ) { base, advisor, selection ->
        mergeStatsSelection(base, advisor, selection, { today }, zone)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = baseState.value.copy(
            localAdvisor = advisorController.state.value,
            selectedCategory = _periodSelection.value.selectedCategory,
        ),
    )

    fun generateLocalAdvice() = advisorController.generateLocalAdvice()

    suspend fun refreshAdvisorAvailability() = advisorController.refreshAdvisorAvailability()

    fun selectCategory(category: Category?) {
        _periodSelection.update { it.copy(selectedCategory = category) }
    }

    private fun setPeriodSelection(period: StatsPeriod): Unit = synchronized(advisorLock) {
        val changed = period != _periodSelection.value.period
        _periodSelection.value = PeriodSelection(period = period, selectedCategory = null)
        if (changed) advisorController.updateRequest(null)
    }

    fun previousPeriod() {
        val current = _periodSelection.value.period
        setPeriodSelection(current.shift(-1) ?: current)
    }

    fun nextPeriod() {
        val current = _periodSelection.value.period
        val next = current.shift(1) ?: return
        if (next.start != null && next.start > today) return
        setPeriodSelection(next)
    }

    /** Select a historical trend bar without navigating away from the statistics screen. */
    fun selectMonth(year: Int, month: Int) {
        val currentToday = today
        val latestYear = currentToday.year
        val latestMonth = currentToday.month.number
        if (year > latestYear || (year == latestYear && month > latestMonth)) return
        setPeriodSelection(periodFor(LocalDate(year, month, 1), StatsRange.MONTH))
    }

    fun selectRange(range: StatsRange) {
        if (range == StatsRange.CUSTOM) return
        setPeriodSelection(periodFor(today, range))
    }

    /** Đổi số tháng hiển thị trên biểu đồ xu hướng (3T / 6T / 12T). */
    fun selectTrendWindow(window: TrendWindow) {
        _trendWindow.value = window
    }

    fun selectCustomPeriod(start: LocalDate, endInclusive: LocalDate) {
        setPeriodSelection(customPeriod(start, endInclusive))
    }

    fun selectTab(index: Int) {
        _selectedTab.value = index
    }

    private val subscriptionFormDelegate = StatsSubscriptionFormDelegate(
        ledgerOrigin = com.notepay.data.local.LedgerUiOrigin(ledgerAuthority,savedStateHandle),
        scope = viewModelScope,
        context = context,
        subscriptionRepo = subscriptionRepo,
        emitFeedback = { _feedback.emit(it) },
        savedStateHandle = savedStateHandle,
    )

    val addSubForm: StateFlow<StatsAddSubscriptionFormState> = subscriptionFormDelegate.addSubForm

    /** Nhận thẳng model gợi ý: tránh truyền nhầm thứ tự 4 tham số rời (hai tham số Long cạnh nhau). */
    fun showAddSubscription(subscription: DetectedSubscription) =
        subscriptionFormDelegate.show(subscription)

    fun updateSubFormName(name: String) = subscriptionFormDelegate.updateName(name)

    fun updateSubFormAmount(amountInput: String) = subscriptionFormDelegate.updateAmount(amountInput)

    fun updateSubFormRepeatMonths(months: Int) = subscriptionFormDelegate.updateRepeatMonths(months)

    fun updateSubFormRemindDays(days: Int) = subscriptionFormDelegate.updateRemindDays(days)

    fun updateSubFormNote(note: String) = subscriptionFormDelegate.updateNote(note)

    fun updateSubFormCategory(categoryId: String) = subscriptionFormDelegate.updateCategory(categoryId)

    fun updateSubFormNextDueDate(dateMs: Long) = subscriptionFormDelegate.updateNextDueDate(dateMs)

    fun dismissSubForm() = subscriptionFormDelegate.dismiss()

    fun saveSubscription() = subscriptionFormDelegate.save()
}

private fun mergeStatsSelection(
    base: StatsUiState,
    advisor: LocalAdvisorUiState,
    selection: PeriodSelection,
    today: () -> LocalDate,
    zone: TimeZone,
): StatsUiState {
    // Selection is also observed on Main; don't expose a completed snapshot
    // for the previous period while the background calculation catches up.
    if (base.currentPeriod != selection.period) {
        return loadingStatsState(selection.period, base.trendWindow, advisor.availability)
    }
    if (base.isLoading) {
        return base.copy(localAdvisor = LocalAdvisorUiState(availability = advisor.availability))
    }
    val effectiveCategory = selection.selectedCategory
    return if (effectiveCategory == null) {
        base.copy(
            localAdvisor = advisor,
            selectedCategory = null,
        )
    } else {
        val currentToday = today()
        base.copy(
            localAdvisor = advisor,
            selectedCategory = effectiveCategory,
            periodExpenseBars = buildPeriodBarPoints(
                transactions = base.transactions,
                type = TransactionType.EXPENSE,
                period = base.currentPeriod,
                selectedCategory = effectiveCategory,
                currentToday = currentToday,
                zone = zone,
            ),
            periodIncomeBars = buildPeriodBarPoints(
                transactions = base.transactions,
                type = TransactionType.INCOME,
                period = base.currentPeriod,
                selectedCategory = effectiveCategory,
                currentToday = currentToday,
                zone = zone,
            ),
        )
    }
}

private fun buildPeriodBarPoints(
    transactions: List<Transaction>,
    type: TransactionType,
    period: StatsPeriod?,
    selectedCategory: Category?,
    currentToday: LocalDate,
    zone: TimeZone,
): List<PeriodBarPoint> = StatsChartMetricsBuilder.buildPeriodBarPoints(
    transactions = transactions,
    type = type,
    period = period,
    selectedCategory = selectedCategory,
    today = currentToday,
    zone = zone,
)

private const val STATS_LOOKBACK_MONTHS = 25

private data class PeriodSelection(
    val period: StatsPeriod,
    val selectedCategory: Category? = null,
)

private data class FilterState(
    val period: StatsPeriod,
    val trendWindow: TrendWindow,
    val vndRates: Map<String, BigDecimal>?,
    val today: LocalDate,
)

private data class StatsQuerySnapshot(
    val range: Pair<Long, Long>?,
    val transactions: List<Transaction>?,
)

private fun loadingStatsState(
    period: StatsPeriod,
    trendWindow: TrendWindow,
    availability: AdvisorAvailability,
): StatsUiState = StatsUiState(
    currentPeriod = period,
    trendWindow = trendWindow,
    localAdvisor = LocalAdvisorUiState(availability = availability),
)

private fun computeStatsQueryRange(
    period: StatsPeriod,
    today: LocalDate,
    zone: TimeZone,
): Pair<Long, Long>? {
    if (period.range == StatsRange.ALL) return null
    val anchorStart = period.start?.takeIf { it < today } ?: today
    val startDate = LocalDate(anchorStart.year, anchorStart.month.number, 1)
        .minus(DatePeriod(months = STATS_LOOKBACK_MONTHS))
    val startMillis = LocalDateTime(startDate.year, startDate.month.number, 1, 0, 0)
        .toInstant(zone)
        .toEpochMilliseconds()
    return startMillis to Long.MAX_VALUE
}
