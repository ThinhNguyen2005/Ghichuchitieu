package com.notepay.domain.usecase

import com.notepay.di.IoDispatcher
import com.notepay.domain.repository.TransactionRepository
import com.notepay.domain.repository.WalletRepository
import com.notepay.domain.shared.SharedTransactionSyncPort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import javax.inject.Inject

class DeleteTransactionUseCase internal constructor(
    private val transactionRepo: TransactionRepository,
    @param:IoDispatcher private val dispatcher: CoroutineDispatcher,
    private val walletRepo: WalletRepository? = null,
    private val sharedWalletCoordinator: SharedTransactionSyncPort? = null,
) {
    @Inject
    constructor(
        transactionRepo: TransactionRepository,
        walletRepo: WalletRepository,
        sharedWalletCoordinator: SharedTransactionSyncPort,
        @IoDispatcher dispatcher: CoroutineDispatcher,
    ) : this(transactionRepo, dispatcher, walletRepo, sharedWalletCoordinator)

    suspend operator fun invoke(id: Long): Result<Unit> = try {
        Result.success(
            withContext(dispatcher) {
                val tx = if (walletRepo != null && sharedWalletCoordinator != null) {
                    transactionRepo.getById(id)
                } else {
                    null
                }
                val wallet = tx?.let { walletRepo?.getById(it.walletId) }
                val handledShared = if (wallet != null && wallet.isShared && sharedWalletCoordinator != null) {
                    sharedWalletCoordinator.deleteSharedTransaction(wallet, id)
                } else {
                    false
                }
                if (!handledShared) {
                    transactionRepo.delete(id)
                }
            },
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        Result.failure(error)
    }
}
