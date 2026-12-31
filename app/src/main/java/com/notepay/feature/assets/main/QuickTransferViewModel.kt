package com.notepay.feature.assets.main

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import com.notepay.data.local.LedgerAuthority
import com.notepay.data.local.LedgerUiOrigin
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.notepay.core.common.suspendRunCatching
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.data.remote.CurrencyRateRepository
import com.notepay.data.remote.CurrencyRateSnapshot
import com.notepay.domain.repository.TransactionRepository
import com.notepay.domain.repository.WalletRepository
import com.notepay.domain.usecase.TransferBetweenWalletsUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.math.BigDecimal
import javax.inject.Inject

/**
 * Root-scoped ViewModel powering [TransferBottomSheet] from the Quick Add menu (`NotePayNavHost`).
 */
@HiltViewModel
class QuickTransferViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    walletRepository: WalletRepository,
    transactionRepository: TransactionRepository,
    private val transferBetweenWalletsUseCase: TransferBetweenWalletsUseCase,
    private val currencyRateRepository: CurrencyRateRepository,
    savedStateHandle: SavedStateHandle,
    private val ledgerAuthority: LedgerAuthority? = null,
) : ViewModel() {

    internal data class WalletSnapshot(
        val wallets: List<WalletAssetItem> = emptyList(),
        val isLoaded: Boolean = false,
        val rates: Map<String, BigDecimal>? = null,
    )

    internal constructor(
        context: Context,
        walletRepository: WalletRepository,
        transactionRepository: TransactionRepository,
        transferBetweenWalletsUseCase: TransferBetweenWalletsUseCase,
        currencyRateRepository: CurrencyRateRepository,
    ) : this(
        context = context,
        walletRepository = walletRepository,
        transactionRepository = transactionRepository,
        transferBetweenWalletsUseCase = transferBetweenWalletsUseCase,
        currencyRateRepository = currencyRateRepository,
        savedStateHandle = SavedStateHandle(),
    )

    private val _ratesSnapshot = MutableStateFlow<CurrencyRateSnapshot?>(null)

    private val _feedback = MutableSharedFlow<UiFeedback>(extraBufferCapacity = 1)
    val feedback = _feedback.asSharedFlow()

    private val ledgerOrigin=LedgerUiOrigin(ledgerAuthority,savedStateHandle)
    private val transferController = TransferFormController(
        ledgerOrigin = ledgerOrigin,
        scope = viewModelScope,
        context = context,
        transferBetweenWalletsUseCase = transferBetweenWalletsUseCase,
        walletsProvider = { walletSnapshot.value.wallets },
        onFeedback = { _feedback.tryEmit(it) },
        savedStateHandle = savedStateHandle,
        ratesProvider = { _ratesSnapshot.value?.rates },
    )

    val form: StateFlow<TransferFormState> = transferController.form

    init {
        viewModelScope.launch {
            _ratesSnapshot.value = suspendRunCatching { currencyRateRepository.getVndRates() }.getOrNull()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    internal val walletSnapshot: StateFlow<WalletSnapshot> = assetsPeriodFlow()
        .flatMapLatest { period ->
            combine(
                walletRepository.observeAll(),
                transactionRepository.observeWalletStats(period.monthStartMillis, period.monthEndMillis),
                _ratesSnapshot,
            ) { allWallets, statsList, ratesSnapshot ->
                WalletSnapshot(
                    wallets = AssetsPortfolioAggregator
                        .buildWalletItems(allWallets.filterNot { it.isArchived }, statsList, ratesSnapshot?.rates),
                    isLoaded = true,
                    rates = ratesSnapshot?.rates,
                )
            }
        }
        .catch { error ->
            if (error is CancellationException) throw error
            emit(WalletSnapshot(isLoaded = true))
        }
        .onEach { snapshot ->
            if (snapshot.isLoaded) transferController.syncAvailableWallets(snapshot.wallets)
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = WalletSnapshot(),
        )

    val wallets: StateFlow<List<WalletAssetItem>> = walletSnapshot
        .map { it.wallets }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList(),
        )

    fun open(fromWalletId: Long? = null) = transferController.open(fromWalletId)

    fun close() = transferController.close()

    fun onFromWalletChanged(walletId: Long) = transferController.onFromWalletChanged(walletId)

    fun onToWalletChanged(walletId: Long) = transferController.onToWalletChanged(walletId)

    fun onAmountChanged(input: String) = transferController.onAmountChanged(input)

    fun onNoteChanged(note: String) = transferController.onNoteChanged(note)

    fun executeTransfer() = transferController.executeTransfer()
}
