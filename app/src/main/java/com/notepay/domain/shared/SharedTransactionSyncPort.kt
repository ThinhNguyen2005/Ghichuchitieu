package com.notepay.domain.shared

import com.notepay.domain.model.Transaction
import com.notepay.domain.model.Wallet

/** Coordinates local transaction changes that need shared-wallet synchronization. */
interface SharedTransactionSyncPort {
    fun prepareTransactionForUpsert(
        wallet: Wallet,
        incoming: Transaction,
        existing: Transaction?,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): Transaction

    suspend fun saveSharedTransaction(wallet: Wallet, write: suspend () -> Long): Long

    suspend fun retryTransactionSync(wallet: Wallet, transactionId: Long): Boolean

    suspend fun deleteSharedTransaction(
        wallet: Wallet,
        txId: Long,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): Boolean
}
