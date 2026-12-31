package com.notepay.feature.assets.shared

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.notepay.R
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.core.navigation.Route
import com.notepay.data.local.LedgerAuthority
import com.notepay.data.local.LedgerUiOrigin
import com.notepay.domain.model.SharedWalletRole
import com.notepay.domain.repository.SharedWalletRepository
import com.notepay.domain.repository.WalletRepository
import com.notepay.domain.shared.SharedWalletPermissionGuard
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class SharedWalletMembersViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val walletRepository: WalletRepository,
    private val sharedWalletRepository: SharedWalletRepository,
    @param:ApplicationContext private val context: Context,
    private val ledgerAuthority: LedgerAuthority,
) : ViewModel() {

    private val origin = LedgerUiOrigin(ledgerAuthority, savedStateHandle)
    private val walletId: Long = savedStateHandle.get<Long>(Route.SharedWalletMembers.ARG_WALLET_ID) ?: 0L

    private val _state = MutableStateFlow(
        SharedWalletMembersUiState(
            currentUserId = sharedWalletRepository.currentUserId().takeIf { origin.isCurrent() },
            isCloudConfigured = sharedWalletRepository.isCloudConfigured,
        ),
    )
    val state: StateFlow<SharedWalletMembersUiState> = _state.asStateFlow()

    private val _feedback = MutableSharedFlow<UiFeedback>(extraBufferCapacity = 1)
    val feedback = _feedback.asSharedFlow()

    init {
        viewModelScope.launch {
            ledgerAuthority.permit.collect {
                if (!origin.isCurrent()) clearStaleState()
            }
        }
        refresh()
    }

    private fun clearStaleState() {
        _state.value = SharedWalletMembersUiState(
            isCloudConfigured = sharedWalletRepository.isCloudConfigured,
            isLoading = false,
            errorMessage = context.getString(R.string.ledger_action_stale),
        )
    }

    fun refresh() {
        if (!origin.isCurrent()) { clearStaleState(); return }
        viewModelScope.launch {
            try {
                _state.update { it.copy(isLoading = true, errorMessage = null) }
                val result = origin.run {
                    val wallet = walletRepository.getById(walletId)
                    val remoteId = wallet?.remoteId
                    if (wallet == null || !wallet.isShared || remoteId.isNullOrBlank()) {
                        return@run SharedWalletMembersUiState(
                            isLoading = false, errorMessage = context.getString(R.string.shared_wallet_not_found),
                            isCloudConfigured = sharedWalletRepository.isCloudConfigured,
                        )
                    }
                    if (!sharedWalletRepository.isCloudConfigured) {
                        return@run SharedWalletMembersUiState(wallet = wallet, isLoading = false, isCloudConfigured = false)
                    }
                    val members = sharedWalletRepository.getMembers(remoteId)
                    val invites = if (SharedWalletPermissionGuard.canManageMembers(wallet)) {
                        sharedWalletRepository.listInvites(remoteId).getOrDefault(emptyList())
                    } else emptyList()
                    SharedWalletMembersUiState(
                        wallet = wallet, members = members.getOrDefault(emptyList()), invites = invites,
                        isLoading = false, isCloudConfigured = true,
                        currentUserId = sharedWalletRepository.currentUserId(),
                        errorMessage = members.exceptionOrNull()?.let { context.getString(R.string.shared_wallet_action_failed, "") },
                    )
                }
                if (origin.isCurrent()) _state.value = result else clearStaleState()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (!origin.isCurrent()) clearStaleState()
                else _state.update { it.copy(isLoading = false, errorMessage = context.getString(R.string.shared_wallet_action_failed, "")) }
            }
        }
    }

    fun updateMember(
        userId: String,
        role: SharedWalletRole,
        spendingLimitMinor: Long?,
    ) {
        val remoteId = managementWallet()?.remoteId ?: return
        runMutation {
            sharedWalletRepository.updateMember(remoteId, userId, role, spendingLimitMinor).getOrThrow()
        }
    }

    fun removeMember(userId: String) {
        val remoteId = managementWallet()?.remoteId ?: return
        runMutation {
            sharedWalletRepository.removeMember(remoteId, userId).getOrThrow()
        }
    }

    fun createInvite(role: SharedWalletRole, expiresInHours: Int, maxUses: Int) {
        val remoteId = managementWallet()?.remoteId ?: return
        runMutation {
            sharedWalletRepository.createInvite(remoteId, role, expiresInHours, maxUses).getOrThrow()
        }
    }

    fun revokeInvite(code: String) {
        if (managementWallet() == null || _state.value.invites.none { it.code == code }) return
        runMutation {
            sharedWalletRepository.revokeInvite(code).getOrThrow()
        }
    }

    private fun managementWallet() = _state.value.wallet?.takeIf {
        origin.isCurrent() && SharedWalletPermissionGuard.canManageMembers(it)
    }

    fun syncNow() {
        if (!origin.isCurrent()) { clearStaleState(); return }
        if (_state.value.isSubmitting) return
        _state.update { it.copy(isSubmitting = true) }
        viewModelScope.launch {
            try {
                val result = origin.run { sharedWalletRepository.syncAllSharedWallets() }
                if (!origin.isCurrent()) { clearStaleState(); return@launch }
                _feedback.emit(result.toSharedWalletSyncFeedback(context))
                if (result.isSuccess) refresh()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (!origin.isCurrent()) clearStaleState()
                else _feedback.emit(UiFeedback(context.getString(R.string.shared_wallet_action_failed, ""), type = FeedbackType.Error))
            } finally {
                if (origin.isCurrent()) _state.update { it.copy(isSubmitting = false) }
            }
        }
    }

    private fun runMutation(block: suspend () -> Unit) {
        if (!origin.isCurrent()) { clearStaleState(); return }
        if (_state.value.isSubmitting) return
        _state.update { it.copy(isSubmitting = true) }
        viewModelScope.launch {
            try {
                origin.run { block() }
                if (!origin.isCurrent()) { clearStaleState(); return@launch }
                refresh()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (!origin.isCurrent()) clearStaleState()
                else _feedback.emit(UiFeedback(context.getString(R.string.shared_wallet_action_failed, ""), type = FeedbackType.Error))
            } finally {
                if (origin.isCurrent()) _state.update { it.copy(isSubmitting = false) }
            }
        }
    }
}
