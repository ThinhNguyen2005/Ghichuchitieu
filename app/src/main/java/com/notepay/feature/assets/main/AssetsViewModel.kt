package com.notepay.feature.assets.main

import android.content.Context
import androidx.lifecycle.SavedStateHandle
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
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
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
    ) : this(
        sharedWalletRepository,
        context,
        walletRepository,
        transactionRepository,
        getDebtSummaryUseCase,
        transferBetweenWalletsUseCase,
        currencyRateRepository,
        savedStateHandle,
    )

    private val retryVersion = MutableStateFlow(0)
    private val _allocationMode = MutableStateFlow(AllocationMode.ASSET)
    private val _adjustBalanceWallet = MutableStateFlow<WalletAssetItem?>(null)
    private val _ratesSnapshot = MutableStateFlow<CurrencyRateSnapshot?>(null)
    private val _isSharedActionSubmitting = MutableStateFlow(false)
    private val _isSyncingOutbox = MutableStateFlow(false)

    private val _feedback = MutableSharedFlow<UiFeedback>(extraBufferCapacity = 1)
    val feedback = _feedback.asSharedFlow()

    private val transferController = TransferFormController(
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

    val state: StateFlow<AssetsUiState> = combine(
        observeAssets(),
        _isSharedActionSubmitting,
        pendingSyncCountFlow,
        _isSyncingOutbox,
    ) { base, sharedSubmitting, pendingCount, syncingOutbox ->
        val cloudConfigured = sharedWalletRepository?.isCloudConfigured == true
        base.copy(
            isCloudConfigured = cloudConfigured,
            isSharedActionSubmitting = sharedSubmitting,
            pendingSyncCount = pendingCount,
            isSyncingOutbox = syncingOutbox,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = AssetsUiState(),
    )

    private data class ObserveTuple(
        val period: AssetsPeriod,
        val allocMode: AllocationMode,
        val adjustWallet: WalletAssetItem?,
        val ratesSnapshot: CurrencyRateSnapshot?,
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observeAssets(): Flow<AssetsUiState> = combine(
        assetsPeriodFlow(),
        retryVersion,
        _allocationMode,
        _adjustBalanceWallet,
        _ratesSnapshot,
    ) { period, _, allocMode, adjustWallet, ratesSnapshot ->
        ObserveTuple(period, allocMode, adjustWallet, ratesSnapshot)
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
                adjustWallet = tuple.adjustWallet,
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
                repo.syncAllSharedWallets().fold(
                    onSuccess = { summary ->
                        val feedback = if (summary.pushedCount == 0 && summary.pulledTransactionsCount == 0) {
                            UiFeedback(
                                message = context.getString(R.string.feedback_outbox_sync_noop),
                                type = FeedbackType.Info,
                            )
                        } else {
                            UiFeedback(
                                message = context.resources.getQuantityString(
                                    R.plurals.shared_wallet_sync_success,
                                    summary.pulledTransactionsCount,
                                    summary.pushedCount,
                                    summary.pulledTransactionsCount,
                                ),
                                type = FeedbackType.Success,
                            )
                        }
                        _feedback.emit(feedback)
                    },
                    onFailure = { err ->
                        _feedback.emit(
                            UiFeedback(
                                message = context.getString(
                                    R.string.shared_wallet_action_failed,
                                    err.message.orEmpty(),
                                ),
                                type = FeedbackType.Error,
                            ),
                        )
                    },
                )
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
                val result = repo.createSharedWallet(name, currencyCode, monthlyBudgetMinor)
                result.fold(
                    onSuccess = { wallet ->
                        suspendRunCatching { repo.startRealtimeSync() }
                        _feedback.emit(
                            UiFeedback(
                                message = context.getString(R.string.shared_wallet_create_success, wallet.name),
                                type = FeedbackType.Success,
                            ),
                        )
                        onCreated(wallet.id)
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
                val result = repo.joinWalletByCode(inviteCode, displayName)
                result.fold(
                    onSuccess = { wallet ->
                        suspendRunCatching { repo.startRealtimeSync() }
                        _feedback.emit(
                            UiFeedback(
                                message = context.getString(R.string.shared_wallet_join_success, wallet.name),
                                type = FeedbackType.Success,
                            ),
                        )
                        onJoined(wallet.id)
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

    fun openAdjustBalance(item: WalletAssetItem) {
        _adjustBalanceWallet.value = item
    }

    fun closeAdjustBalance() {
        _adjustBalanceWallet.value = null
    }

    fun submitAdjustBalance(walletId: Long, newBalanceCents: Long) {
        viewModelScope.launch {
            try {
                val targetWallet = walletRepository.getById(walletId) ?: return@launch
                val currentItem = state.value.wallets.firstOrNull { it.wallet.id == walletId }
                    ?: state.value.archivedWallets.firstOrNull { it.wallet.id == walletId }
                val currentBalanceCents = currentItem?.balance?.amountInCents ?: targetWallet.initialBalance.amountInCents
                val diff = newBalanceCents - currentBalanceCents
                val newInitial = targetWallet.initialBalance.amountInCents + diff
                val updatedWallet = targetWallet.copy(initialBalance = Money(newInitial))
                walletRepository.upsert(updatedWallet)
                _adjustBalanceWallet.value = null
                _feedback.emit(
                    UiFeedback(
                        message = context.getString(R.string.wallet_adjust_success),
                        type = FeedbackType.Success,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _feedback.emit(
                    UiFeedback(
                        message = context.getString(R.string.wallet_update_failed),
                        type = FeedbackType.Error,
                    ),
                )
            }
        }
    }

    fun openPayCreditCard(walletId: Long) = transferController.openPayCreditCard(walletId)

    fun setActiveWallet(walletId: Long) {
        viewModelScope.launch {
            try {
                walletRepository.setActive(walletId)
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
