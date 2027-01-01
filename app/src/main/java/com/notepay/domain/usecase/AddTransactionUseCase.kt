package com.notepay.domain.usecase

import com.notepay.core.platform.notification.BudgetAlertNotifier
import com.notepay.di.IoDispatcher
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.model.Wallet
import com.notepay.domain.repository.TransactionRepository
import com.notepay.domain.repository.WalletRepository
import com.notepay.domain.shared.SharedTransactionSyncPort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * Thêm (hoặc cập nhật) một giao dịch.
 *
 * Quy tắc nghiệp vụ:
 *  - Ví phải tồn tại trong DB
 *  - Nếu là Ví chung, kiểm tra phân quyền trước khi ghi và xếp hàng vào SyncOutbox
 *  - Validation đã được enforce ở Transaction.init
 *  - Mọi thao tác DB chạy trên IoDispatcher
 *
 * Trả về Result<Long>:
 *  - success: row id của transaction vừa lưu
 *  - failure: lỗi nghiệp vụ (không tìm thấy ví, thiếu quyền, …)
 */
class AddTransactionUseCase internal constructor(
    private val transactionRepo: TransactionRepository,
    private val walletRepo: WalletRepository,
    @param:IoDispatcher private val dispatcher: CoroutineDispatcher,
    private val budgetAlertNotifier: BudgetAlertNotifier? = null,
    private val sharedWalletCoordinator: SharedTransactionSyncPort? = null,
) {
    @Inject
    constructor(
        transactionRepo: TransactionRepository,
        walletRepo: WalletRepository,
        @IoDispatcher dispatcher: CoroutineDispatcher,
        sharedWalletCoordinator: SharedTransactionSyncPort,
        budgetAlertNotifier: BudgetAlertNotifier?,
    ) : this(transactionRepo, walletRepo, dispatcher, budgetAlertNotifier, sharedWalletCoordinator)

    suspend operator fun invoke(transaction: Transaction): Result<Long> = invoke(transaction, pendingAutoCapture = false)

    suspend fun addPendingAutoCapture(transaction: Transaction): Result<Long> =
        invoke(transaction, pendingAutoCapture = true)

    private suspend fun invoke(transaction: Transaction, pendingAutoCapture: Boolean): Result<Long> = try {
        Result.success(
            withContext(dispatcher) {
                val normalized = if (!pendingAutoCapture && transaction.id == 0L) {
                    transaction.copy(remoteId = null, operationId = null, deletedAtEpochMs = null)
                } else {
                    transaction
                }
                if (pendingAutoCapture && normalized.id == 0L && !normalized.operationId.isNullOrBlank()) {
                    transactionRepo.getByOperationId(normalized.operationId)?.takeIf {
                        it.isAutoCapture && it.walletId == normalized.walletId
                    }?.let { return@withContext it.id }
                }
                val wallet = walletRepo.getById(normalized.walletId)
                    ?: error("Wallet ${normalized.walletId} not found")
                val existing = if (normalized.id != 0L && wallet.isShared) {
                    transactionRepo.getById(normalized.id)
                } else {
                    null
                }
                val prepared = sharedWalletCoordinator?.prepareTransactionForUpsert(
                    wallet = wallet,
                    incoming = normalized,
                    existing = existing,
                ) ?: normalized

                val id = if (wallet.isShared && sharedWalletCoordinator != null) {
                    sharedWalletCoordinator.saveSharedTransaction(wallet) {
                        val insertedId = if (pendingAutoCapture) {
                            transactionRepo.upsertPendingAutoCapture(prepared)
                        } else {
                            transactionRepo.upsert(prepared)
                        }
                        prepared.id.takeIf { it > 0L } ?: insertedId
                    }
                } else if (pendingAutoCapture) {
                    transactionRepo.upsertPendingAutoCapture(prepared)
                } else {
                    transactionRepo.upsert(prepared)
                }
                notifyBudgetAlertSafely(prepared)
                id
            },
        )
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (error: Throwable) {
        Result.failure(error)
    }

    suspend fun invokeInTransaction(transaction: Transaction, deferWidgetRefresh: Boolean = false): Long {
        val wallet = walletRepo.getById(transaction.walletId)
            ?: error("Wallet ${transaction.walletId} not found")
        val prepared = sharedWalletCoordinator?.prepareTransactionForUpsert(
            wallet = wallet,
            incoming = transaction,
            existing = null,
        ) ?: transaction
        val insertedId = if (deferWidgetRefresh) {
            transactionRepo.upsertInTransaction(prepared)
        } else {
            transactionRepo.upsert(prepared)
        }
        val savedId = prepared.id.takeIf { it > 0L } ?: insertedId
        if (wallet.isShared && sharedWalletCoordinator != null) {
            sharedWalletCoordinator.enqueueSharedTransactionInTransaction(wallet, savedId)
        }
        return savedId
    }

    fun scheduleSharedSyncIfNeeded(wallet: Wallet) {
        if (wallet.isShared) {
            sharedWalletCoordinator?.scheduleSync()
        }
    }

    suspend fun afterTransactionCommitted(transaction: Transaction) = withContext(dispatcher) {
        val wallet = walletRepo.getById(transaction.walletId)
        if (wallet?.isShared == true) {
            sharedWalletCoordinator?.scheduleSync()
        }
        notifyBudgetAlertSafely(transaction)
    }

    private suspend fun notifyBudgetAlertSafely(transaction: Transaction) {
        if (transaction.type != TransactionType.EXPENSE) return
        try {
            budgetAlertNotifier?.checkAndNotify(transaction.walletId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Budget alerts run after the transaction commit.
        }
    }

    suspend fun isAutoCaptureSaved(operationId: String): Boolean = withContext(dispatcher) {
        transactionRepo.getByOperationId(operationId)?.isAutoCapture == true
    }
}
