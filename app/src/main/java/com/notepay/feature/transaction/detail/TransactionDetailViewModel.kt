package com.notepay.feature.transaction.detail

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
import com.notepay.di.IoDispatcher
import com.notepay.domain.model.SyncStatus
import com.notepay.domain.repository.SharedWalletRepository
import com.notepay.domain.repository.TransactionRepository
import com.notepay.domain.repository.WalletRepository
import com.notepay.domain.shared.SharedWalletPermissionGuard
import com.notepay.domain.shared.SharedTransactionSyncPort
import com.notepay.core.navigation.Route
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class TransactionDetailViewModel @Inject constructor(
    private val transactionRepository: TransactionRepository,
    private val walletRepository: WalletRepository,
    savedStateHandle: SavedStateHandle,
    @param:ApplicationContext private val context: Context,
    private val sharedWalletSyncCoordinator: SharedTransactionSyncPort,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val sharedWalletRepository: SharedWalletRepository? = null,
    private val ledgerAuthority: LedgerAuthority? = null,
) : ViewModel() {

    /**
     * Route độc lập lấy id từ nav args; ở chế độ hai pane thì để `null` rồi gọi [select]
     * khi người dùng chọn một dòng trong danh sách.
     */
    private val initialTransactionId: Long? =
        savedStateHandle.get<Long>(Route.TransactionDetail.ARG_ID)

    private val _state = MutableStateFlow(TransactionDetailUiState())
    val state = _state.asStateFlow()

    private val _feedback = MutableSharedFlow<UiFeedback>(extraBufferCapacity = 1)
    val feedback = _feedback.asSharedFlow()

    private val ledgerOrigin=LedgerUiOrigin(ledgerAuthority,savedStateHandle)
    private var observeJob: Job? = null

    init {
        select(initialTransactionId)
    }

    /**
     * Đổi giao dịch đang hiển thị. Job cũ bị hủy trước khi quan sát id mới để tránh
     * hai luồng repo cùng ghi vào [state] khi người dùng bấm nhanh nhiều dòng.
     */
    fun select(transactionId: Long?) {
        observeJob?.cancel()
        if (transactionId == null || transactionId <= 0L) {
            _state.value = TransactionDetailUiState(
                isLoading = false,
                error = context.getString(R.string.error_transaction_not_found),
            )
            return
        }
        observeJob = viewModelScope.launch {
            _state.value = TransactionDetailUiState()
            transactionRepository.observeById(transactionId)
                .catch { error ->
                    if (error is CancellationException) throw error
                    _state.update {
                        it.copy(
                            isLoading = false,
                            error = error.message ?: context.getString(R.string.error_transaction_load_failed),
                        )
                    }
                }
                .collect { tx ->
                    val wallet = tx?.let { walletRepository.getById(it.walletId) }
                    val canEdit = if (tx == null || wallet == null) {
                        true
                    } else {
                        SharedWalletPermissionGuard.canEditTransaction(
                            wallet = wallet,
                            transaction = tx,
                            currentUserId = sharedWalletRepository?.currentUserId(),
                        )
                    }
                    _state.update {
                        it.copy(
                            transaction = tx,
                            walletName = wallet?.name,
                            canEdit = canEdit,
                            isLoading = false,
                            error = if (tx == null) context.getString(R.string.error_transaction_not_found) else null,
                        )
                    }
                }
        }
    }

    fun retrySync() {
        val current = _state.value
        val transaction = current.transaction ?: return
        if (!current.canEdit || current.isRetryingSync || transaction.syncStatus != SyncStatus.FAILED) return
        _state.update { it.copy(isRetryingSync = true, syncRetryFailed = false) }
        viewModelScope.launch(ioDispatcher) {
            var failed = false
            var offlineError = false
            try {
                failed = ledgerOrigin.run {
                    val wallet = checkNotNull(walletRepository.getById(transaction.walletId))
                    !sharedWalletSyncCoordinator.retryTransactionSync(wallet,transaction.id)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                failed = true
                val msg = err.message.orEmpty()
                offlineError = msg.contains("network", ignoreCase = true) ||
                    msg.contains("offline", ignoreCase = true) ||
                    msg.contains("connect", ignoreCase = true) ||
                    msg.contains("timeout", ignoreCase = true)
            } finally {
                _state.update {
                    if (it.transaction?.id == transaction.id) {
                        it.copy(
                            isRetryingSync = false,
                            syncRetryFailed = failed && it.transaction.syncStatus == SyncStatus.FAILED,
                        )
                    } else {
                        it
                    }
                }
            }
            if (!failed) {
                _feedback.emit(
                    UiFeedback(
                        message = context.getString(R.string.feedback_transaction_sync_retried_success),
                        type = FeedbackType.Success,
                    ),
                )
            } else {
                _feedback.emit(
                    UiFeedback(
                        message = context.getString(R.string.feedback_transaction_sync_retry_failed),
                        actionLabel = context.getString(R.string.action_retry_transaction_sync),
                        type = if (offlineError) FeedbackType.Offline else FeedbackType.Error,
                        duration = FeedbackDuration.Long,
                        onAction = ::retrySync,
                    ),
                )
            }
        }
    }
}
