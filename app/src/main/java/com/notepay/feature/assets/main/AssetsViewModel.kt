package com.notepay.feature.assets.main

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import com.notepay.data.local.LedgerAuthority
import com.notepay.data.local.LedgerUiOrigin
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.notepay.R
import com.notepay.core.common.suspendRunCatching
import com.notepay.core.platform.widget.WidgetUpdateHelper
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.data.remote.CurrencyRateRepository
import com.notepay.data.remote.CurrencyRateSnapshot
import com.notepay.domain.money.Money
import com.notepay.domain.repository.SharedWalletRepository
import com.notepay.domain.repository.TransactionRepository
import com.notepay.domain.repository.WalletRepository
import com.notepay.domain.usecase.TransferBetweenWalletsUseCase
import com.notepay.domain.usecase.debt.GetDebtSummaryUseCase
import com.notepay.feature.assets.shared.toSharedWalletSyncFeedback
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject

@HiltViewModel
class AssetsViewModel internal constructor(
    private val sharedWalletRepository: SharedWalletRepository? = null,
    @param:ApplicationContext private val context: Context,
    private val walletRepository: WalletRepository,
    private val transactionRepository: TransactionRepository,
    private val getDebtSummaryUseCase: GetDebtSummaryUseCase,
    private val transferBetweenWalletsUseCase: TransferBetweenWalletsUseCase,
    private val currencyRateRepository: CurrencyRateRepository,
    savedStateHandle: SavedStateHandle = SavedStateHandle(),
    private val onDefaultWalletChanged: (Context) -> Unit = WidgetUpdateHelper::notifyDefaultWalletChanged,
    private val ledgerAuthority: LedgerAuthority? = null,
) : ViewModel() {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        walletRepository: WalletRepository,
        transactionRepository: TransactionRepository,
        getDebtSummaryUseCase: GetDebtSummaryUseCase,
        transferBetweenWalletsUseCase: TransferBetweenWalletsUseCase,
        currencyRateRepository: CurrencyRateRepository,
        sharedWalletRepository: SharedWalletRepository,
        savedStateHandle: SavedStateHandle,
        ledgerAuthority: LedgerAuthority,
    ) : this(
        sharedWalletRepository,
        context,
        walletRepository,
        transactionRepository,
        getDebtSummaryUseCase,
        transferBetweenWalletsUseCase,
        currencyRateRepository,
        savedStateHandle,
        ledgerAuthority = ledgerAuthority,
    )

    private val retryVersion = MutableStateFlow(0)
    private val _allocationMode = MutableStateFlow(AllocationMode.ASSET)
    private val _adjustBalanceWallet = MutableStateFlow<WalletBalanceAdjustmentTarget?>(null)
    private val adjustBalanceSubmission = MutableStateFlow<Any?>(null)
    private val _ratesSnapshot = MutableStateFlow<CurrencyRateSnapshot?>(null)
    private val _isSharedActionSubmitting = MutableStateFlow(false)
    private val _isSyncingOutbox = MutableStateFlow(false)

    private val _feedback = MutableSharedFlow<UiFeedback>(extraBufferCapacity = 1)
    val feedback = _feedback.asSharedFlow()

    private val ledgerOrigin=LedgerUiOrigin(ledgerAuthority,savedStateHandle)
    private val transferController = TransferFormController(
        ledgerOrigin = ledgerOrigin,
        scope = viewModelScope,
        context = context,
        transferBetweenWalletsUseCase = transferBetweenWalletsUseCase,
        walletsProvider = { state.value.wallets },
        onFeedback = { _feedback.tryEmit(it) },
        savedStateHandle = savedStateHandle,
        ratesProvider = { _ratesSnapshot.value?.rates },
    )

    val transferForm: StateFlow<TransferFormState> = transferController.form

    init {
        viewModelScope.launch {
            val snapshot = suspendRunCatching { currencyRateRepository.getVndRates() }.getOrNull()
            _ratesSnapshot.value = snapshot
        }
        if (sharedWalletRepository?.isCloudConfigured == true) {
            viewModelScope.launch {
                suspendRunCatching { sharedWalletRepository.startRealtimeSync() }
            }
        }
    }

    private val pendingSyncCountFlow: Flow<Int> =
        sharedWalletRepository?.observePendingSyncCount() ?: flowOf(0)

    // Keep the displayed sheet and submission state independent of repository
    // queries, so refreshing the portfolio cannot discard the user's draft.
    private val adjustmentAdmission = ledgerAuthority?.permit?.map { ledgerOrigin.isCurrent() } ?: flowOf(true)
    private val adjustmentState = combine(_adjustBalanceWallet, adjustBalanceSubmission, adjustmentAdmission) { target, submission, admitted ->
        if (admitted && ledgerOrigin.isCurrent()) target to (submission != null) else null to false
    }

    val state: StateFlow<AssetsUiState> = combine(
        observeAssets(),
        _isSharedActionSubmitting,
        pendingSyncCountFlow,
        _isSyncingOutbox,
        adjustmentState,
    ) { base, sharedSubmitting, pendingCount, syncingOutbox, adjustment ->
        val cloudConfigured = sharedWalletRepository?.isCloudConfigured == true
        base.copy(
            isCloudConfigured = cloudConfigured,
            isSharedActionSubmitting = sharedSubmitting,
            pendingSyncCount = pendingCount,
            isSyncingOutbox = syncingOutbox,
            adjustBalanceWallet = adjustment.first,
            isAdjustBalanceSubmitting = adjustment.second,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = AssetsUiState(),
    )

    private data class ObserveTuple(
        val period: AssetsPeriod,
        val allocMode: AllocationMode,
        val ratesSnapshot: CurrencyRateSnapshot?,
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observeAssets(): Flow<AssetsUiState> = combine(
        assetsPeriodFlow(),
        retryVersion,
        _allocationMode,
        _ratesSnapshot,
    ) { period, _, allocMode, ratesSnapshot ->
        ObserveTuple(period, allocMode, ratesSnapshot)
    }.flatMapLatest { tuple ->
        combine(
            walletRepository.observeAll(),
            transactionRepository.observeWalletStats(tuple.period.monthStartMillis, tuple.period.monthEndMillis),
            transactionRepository.observeRecentNonTransfers(tuple.period.comparisonStartMillis),
            getDebtSummaryUseCase(),
        ) { wallets, walletStats, nonTransferTxs, debtSummary ->
            AssetsPortfolioAggregator.buildAssetsState(
                wallets = wallets,
                walletStats = walletStats,
                nonTransferTxs = nonTransferTxs,
                debtSummary = debtSummary,
                allocationMode = tuple.allocMode,
                ratesSnapshot = tuple.ratesSnapshot,
            ).copy(rates = tuple.ratesSnapshot?.rates)
        }.onStart { emit(AssetsUiState()) }
            .catch { error ->
                if (error is CancellationException) throw error
                emit(AssetsUiState(isLoading = false, hasError = true))
            }
    }

    fun retryLoading() {
        retryVersion.update { it + 1 }
    }

    fun syncPendingOutbox() {
        val repo = sharedWalletRepository ?: return
        if (_isSyncingOutbox.value) return
        _isSyncingOutbox.value = true
        viewModelScope.launch {
            try {
                val result = ledgerOrigin.result { repo.syncAllSharedWallets() }
                if (ledgerOrigin.isCurrent()) result.getOrNull()?.let { _feedback.emit(it.toSharedWalletSyncFeedback(context)) }
            } finally {
                _isSyncingOutbox.value = false
            }
        }
    }

    fun createSharedWallet(
        name: String,
        currencyCode: String,
        monthlyBudgetMinor: Long?,
        onCreated: (Long) -> Unit = {},
    ) {
        val repo = sharedWalletRepository ?: return
        if (_isSharedActionSubmitting.value) return
        _isSharedActionSubmitting.value = true
        viewModelScope.launch {
            try {
                val result = ledgerOrigin.result { repo.createSharedWallet(name, currencyCode, monthlyBudgetMinor).getOrThrow() }
                result.fold(
                    onSuccess = { wallet ->
                        if (!ledgerOrigin.isCurrent()) return@launch
                        ledgerOrigin.result { repo.startRealtimeSync() }
                        if (!ledgerOrigin.isCurrent()) return@launch
                        _feedback.emit(
                            UiFeedback(
                                message = context.getString(R.string.shared_wallet_create_success, wallet.name),
                                type = FeedbackType.Success,
                            ),
                        )
                        if (ledgerOrigin.isCurrent()) onCreated(wallet.id)
                    },
                    onFailure = { err ->
                        _feedback.emit(
                            UiFeedback(
                                message = context.getString(R.string.shared_wallet_action_failed, err.message.orEmpty()),
                                type = FeedbackType.Error,
                            ),
                        )
                    },
                )
            } finally {
                _isSharedActionSubmitting.value = false
            }
        }
    }

    fun joinSharedWallet(
        inviteCode: String,
        displayName: String,
        onJoined: (Long) -> Unit = {},
    ) {
        val repo = sharedWalletRepository ?: return
        if (_isSharedActionSubmitting.value) return
        _isSharedActionSubmitting.value = true
        viewModelScope.launch {
            try {
                val result = ledgerOrigin.result { repo.joinWalletByCode(inviteCode, displayName).getOrThrow() }
                result.fold(
                    onSuccess = { wallet ->
                        if (!ledgerOrigin.isCurrent()) return@launch
                        ledgerOrigin.result { repo.startRealtimeSync() }
                        if (!ledgerOrigin.isCurrent()) return@launch
                        _feedback.emit(
                            UiFeedback(
                                message = context.getString(R.string.shared_wallet_join_success, wallet.name),
                                type = FeedbackType.Success,
                            ),
                        )
                        if (ledgerOrigin.isCurrent()) onJoined(wallet.id)
                    },
                    onFailure = { err ->
                        _feedback.emit(
                            UiFeedback(
                                message = context.getString(R.string.shared_wallet_action_failed, err.message.orEmpty()),
                                type = FeedbackType.Error,
                            ),
                        )
                    },
                )
            } finally {
                _isSharedActionSubmitting.value = false
            }
        }
    }

    fun onAllocationModeChanged(mode: AllocationMode) {
        _allocationMode.value = mode
    }

    fun openAdjustBalance(item: WalletAssetItem): WalletBalanceAdjustmentTarget {
        // A new sheet has its own identity; a stale origin cannot open a sheet.
        return WalletBalanceAdjustmentTarget(UUID.randomUUID().toString(), item).also {
            if (ledgerOrigin.isCurrent()) _adjustBalanceWallet.value = it
        }
    }

    fun isAdjustmentOriginCurrent(): Boolean = ledgerOrigin.isCurrent()

    fun closeAdjustBalance(target: WalletBalanceAdjustmentTarget) {
        _adjustBalanceWallet.compareAndSet(target, null)
    }

    fun submitAdjustBalance(target: WalletBalanceAdjustmentTarget, newBalanceCents: Long) {
        if (_adjustBalanceWallet.value !== target || !ledgerOrigin.isCurrent()) return
        val submission = Any()
        if (!adjustBalanceSubmission.compareAndSet(null, submission)) return
        val job = viewModelScope.launch {
            try {
                if (_adjustBalanceWallet.value !== target || !ledgerOrigin.isCurrent()) return@launch
                ledgerOrigin.run {
                    walletRepository.adjustPersonalBalance(
                        target.item.wallet.id,
                        target.item.wallet.currencyCode,
                        Money(newBalanceCents),
                    )
                }
                if (!ledgerOrigin.isCurrent()) return@launch
                _adjustBalanceWallet.compareAndSet(target, null)
                _feedback.emit(
                    UiFeedback(
                        message = context.getString(R.string.wallet_adjust_success),
                        type = FeedbackType.Success,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (ledgerOrigin.isCurrent()) _feedback.emit(
                    UiFeedback(
                        message = context.getString(R.string.wallet_update_failed),
                        type = FeedbackType.Error,
                    ),
                )
            } finally {
                adjustBalanceSubmission.compareAndSet(submission, null)
            }
        }
        // Release even if the scope is cancelled before the coroutine body starts.
        // A late completion cannot clear a newer submission.
        job.invokeOnCompletion { adjustBalanceSubmission.compareAndSet(submission, null) }
    }

    fun openPayCreditCard(walletId: Long) = transferController.openPayCreditCard(walletId)

    fun setActiveWallet(walletId: Long) {
        viewModelScope.launch {
            try {
                ledgerOrigin.run { walletRepository.setActive(walletId) }
                try {
                    onDefaultWalletChanged(context)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // The wallet mutation succeeded. Widget failure must not report it as failed.
                }
                _feedback.tryEmit(
                    UiFeedback(
                        message = context.getString(R.string.feedback_wallet_set_active),
                        type = FeedbackType.Success,
                    ),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _feedback.tryEmit(
                    UiFeedback(
                        message = context.getString(R.string.feedback_wallet_switch_failed),
                        type = FeedbackType.Error,
                    ),
                )
            }
        }
    }

    fun openTransferSheet(fromWalletId: Long? = null) = transferController.open(fromWalletId)

    fun closeTransferSheet() = transferController.close()

    fun onTransferFromWalletChanged(walletId: Long) = transferController.onFromWalletChanged(walletId)

    fun onTransferToWalletChanged(walletId: Long) = transferController.onToWalletChanged(walletId)

    fun onTransferAmountChanged(input: String) = transferController.onAmountChanged(input)

    fun onTransferNoteChanged(note: String) = transferController.onNoteChanged(note)

    fun executeTransfer() = transferController.executeTransfer()
}
