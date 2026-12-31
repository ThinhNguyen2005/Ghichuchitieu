package com.notepay.feature.billsplit.main

import com.notepay.domain.model.ReconciledTransactionException
import com.notepay.domain.model.StaleLedgerDraftException
import android.content.Context
import androidx.annotation.MainThread
import androidx.lifecycle.ViewModel
import com.notepay.data.local.LedgerAuthority
import com.notepay.data.local.LedgerUiOrigin
import androidx.lifecycle.viewModelScope
import com.notepay.R
import com.notepay.data.remote.VietQrBankRepository
import com.notepay.core.designsystem.formatter.MoneyFormatter
import com.notepay.domain.model.BillSplitSettlementResult
import com.notepay.domain.model.VietQrBank
import com.notepay.domain.money.Money
import com.notepay.domain.repository.BillSplitRepository
import com.notepay.domain.repository.TransactionRepository
import com.notepay.domain.repository.WalletRepository
import com.notepay.domain.usecase.AddTransactionUseCase
import com.notepay.domain.usecase.billsplit.SettleBillSplitsUseCase
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.UiFeedback
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlin.time.Clock

@HiltViewModel
class BillSplitViewModel @Inject constructor(
    @param:ApplicationContext private val appContext: Context,
    private val billSplitRepository: BillSplitRepository,
    private val transactionRepository: TransactionRepository,
    private val walletRepository: WalletRepository,
    private val addTransaction: AddTransactionUseCase,
    private val settleBillSplitsUseCase: SettleBillSplitsUseCase,
    private val vietQrBankRepository: VietQrBankRepository,
    private val ledgerAuthority: LedgerAuthority? = null,
) : ViewModel() {

    private val ledgerOrigin=LedgerUiOrigin(ledgerAuthority)
    private val _feedback = MutableSharedFlow<UiFeedback>(extraBufferCapacity = 1)
    val feedback = _feedback.asSharedFlow()

    private val _settledFeedback = MutableSharedFlow<UiFeedback>(extraBufferCapacity = 1)
    val settledFeedback = _settledFeedback.asSharedFlow()

    private val _banks = MutableStateFlow<List<VietQrBank>>(emptyList())

    private fun str(resId: Int): String = appContext.getString(resId)
    private fun str(resId: Int, vararg args: Any): String = appContext.getString(resId, *args)

    init {
        viewModelScope.launch {
            _banks.value = vietQrBankRepository.getBanks()
        }
    }

    val state = combine(
        billSplitRepository.observeUnpaid(),
        billSplitRepository.observePaid(),
        transactionRepository.observeAll(),
        walletRepository.observeAll(),
        _banks,
    ) { unpaid, paid, transactions, wallets, banks ->
        val activeWallet = wallets.find { it.isActive } ?: wallets.firstOrNull()
        val unpaidItems = unpaid.map { split ->
            val parent = transactions.find { it.id == split.transactionId }
            val wallet = wallets.find { it.id == parent?.walletId }
            BillSplitItemState(split, parent, wallet)
        }

        val paidItems = paid.map { split ->
            val parent = transactions.find { it.id == split.transactionId }
            BillSplitItemState(split, parent, null)
        }

        BillSplitUiState(
            unpaidSplits = unpaidItems,
            paidSplits = paidItems,
            recentTransactions = transactions,
            wallets = wallets,
            activeWallet = activeWallet,
            banks = banks,
            isLoading = false,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = BillSplitUiState(),
    )

    private val _createSubmission = MutableStateFlow<BillSplitCreateSubmission?>(null)
    internal val createSubmission = _createSubmission.asStateFlow()
    internal val createEpoch by lazy {
        billSplitRepository.observeLedgerEpoch().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    }

    @MainThread
    internal fun createBillSplits(
        requestId: String, expectedEpoch: String, transactionId: Long, amounts: List<Pair<String, Long>>,
    ) {
        val current = _createSubmission.value
        if (current?.status == BillSplitCreateStatus.Saving ||
            (current?.requestId == requestId && current.epoch == expectedEpoch && current.status == BillSplitCreateStatus.Saved)
        ) {
            return
        }
        _createSubmission.value = BillSplitCreateSubmission(requestId, expectedEpoch, BillSplitCreateStatus.Saving)
        val snapshot = amounts.toList()
        viewModelScope.launch {
            val status = try {
                if (ledgerOrigin.run { billSplitRepository.createOnce(requestId, expectedEpoch, transactionId, snapshot) }) {
                    BillSplitCreateStatus.Saved
                } else {
                    BillSplitCreateStatus.ChangedAfterSave
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: StaleLedgerDraftException) {
                BillSplitCreateStatus.StaleDraft
            } catch (_: Exception) {
                BillSplitCreateStatus.Failed
            }
            _createSubmission.value = BillSplitCreateSubmission(requestId, expectedEpoch, status)
        }
    }

    fun markAsPaidManually(splitId: Long) {
        viewModelScope.launch {
            try {
                val split = billSplitRepository.getById(splitId) ?: error(str(R.string.error_bill_split_not_found))
                if (split.isPaid) return@launch

                ledgerOrigin.run { billSplitRepository.markAsPaid(splitId, Clock.System.now()) }
                _feedback.emit(
                    UiFeedback(
                        str(R.string.feedback_bill_split_marked_paid),
                        type = FeedbackType.Success
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _feedback.emit(
                    UiFeedback(
                        str(R.string.feedback_bill_split_mark_failed),
                        type = FeedbackType.Error
                    )
                )
            }
        }
    }

    fun deleteBillSplit(splitId: Long) {
        viewModelScope.launch {
            try {
                ledgerOrigin.run { billSplitRepository.delete(splitId) }
                _feedback.emit(
                    UiFeedback(
                        str(R.string.feedback_bill_split_deleted),
                        type = FeedbackType.Success
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: ReconciledTransactionException) {
                _feedback.emit(UiFeedback(str(R.string.feedback_reconciliation_locked), type = FeedbackType.Error))
            } catch (_: Exception) {
                _feedback.emit(
                    UiFeedback(
                        str(R.string.feedback_bill_split_delete_failed),
                        type = FeedbackType.Error
                    )
                )
            }
        }
    }

    fun updateWalletForQr(
        walletId: Long,
        bankBin: String,
        accountNumber: String,
        accountName: String,
    ) {
        viewModelScope.launch {
            try {
                ledgerOrigin.run {
                val current = walletRepository.observeAll().firstOrNull()?.find { it.id == walletId }
                    ?: error(str(R.string.error_wallet_not_found))
                val updated = current.copy(
                    bankBin = bankBin.ifBlank { null },
                    accountNumber = accountNumber.ifBlank { null },
                    accountName = accountName.ifBlank { null },
                )
                walletRepository.upsert(updated)
                }
                _feedback.emit(
                    UiFeedback(
                        str(R.string.feedback_vietqr_saved),
                        type = FeedbackType.Success
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _feedback.emit(
                    UiFeedback(
                        str(R.string.feedback_vietqr_failed),
                        type = FeedbackType.Error
                    )
                )
            }
        }
    }

    fun markDebtorAsPaid(debtorName: String, splitIds: List<Long>) {
        markDebtorAsPaidWithReconciliation(debtorName, splitIds, null)
    }

    fun markDebtorAsPaidWithReconciliation(
        @Suppress("UnusedParameter") debtorName: String,
        splitIds: List<Long>,
        incomeTxId: Long?,
    ) {
        viewModelScope.launch {
            val distinctIds = splitIds.distinct()
            if (distinctIds.isEmpty()) {
                _feedback.emit(
                    UiFeedback(
                        str(R.string.feedback_bill_split_nothing_settled),
                        type = FeedbackType.Info,
                    ),
                )
                return@launch
            }

            val result = ledgerOrigin.result { settleBillSplitsUseCase.settleWithReconciliation(
                splitIds = distinctIds,
                incomeTxId = incomeTxId,
            ).getOrThrow() }
            val outcome = result.getOrElse {
                _feedback.emit(
                    UiFeedback(
                        str(R.string.feedback_bill_split_mark_failed),
                        type = FeedbackType.Error,
                    ),
                )
                return@launch
            }

            when (outcome) {
                is BillSplitSettlementResult.Settled -> {
                    val msg = if (outcome.reconciled) {
                        str(R.string.feedback_bill_split_reconciled)
                    } else {
                        str(R.string.feedback_bill_split_marked_paid)
                    }
                    _settledFeedback.emit(UiFeedback(msg, type = FeedbackType.Success))
                }
                is BillSplitSettlementResult.Partial -> _feedback.emit(
                    UiFeedback(
                        str(R.string.feedback_bill_split_partial_settled, outcome.updatedCount, outcome.requestedCount),
                        type = FeedbackType.Warning,
                    ),
                )
                BillSplitSettlementResult.NothingSettled -> _feedback.emit(
                    UiFeedback(
                        str(R.string.feedback_bill_split_nothing_settled),
                        type = FeedbackType.Info,
                    ),
                )
                BillSplitSettlementResult.InvalidIncomeTransaction -> _feedback.emit(
                    UiFeedback(
                        str(R.string.feedback_bill_split_reconcile_invalid_tx),
                        type = FeedbackType.Error,
                    ),
                )
                BillSplitSettlementResult.SharedWalletUnsupported -> _feedback.emit(
                    UiFeedback(str(R.string.feedback_bill_split_reconcile_shared_unsupported), type = FeedbackType.Error),
                )
                BillSplitSettlementResult.IncomeAlreadyUsed -> _feedback.emit(
                    UiFeedback(
                        str(R.string.feedback_bill_split_reconcile_tx_used),
                        type = FeedbackType.Error,
                    ),
                )
                is BillSplitSettlementResult.AmountMismatch -> _feedback.emit(
                    UiFeedback(
                        str(
                            R.string.feedback_bill_split_reconcile_amount_mismatch,
                            MoneyFormatter.format(Money(outcome.actualCents)),
                            MoneyFormatter.format(Money(outcome.expectedCents)),
                        ),
                        type = FeedbackType.Error,
                    ),
                )
                BillSplitSettlementResult.PartialConflict -> _feedback.emit(
                    UiFeedback(
                        str(R.string.feedback_bill_split_reconcile_partial_conflict),
                        type = FeedbackType.Warning,
                    ),
                )
            }
        }
    }

    private val _selectedTab = MutableStateFlow(0)
    val selectedTab: StateFlow<Int> = _selectedTab.asStateFlow()

    fun selectTab(index: Int) {
        _selectedTab.value = index
    }
}
