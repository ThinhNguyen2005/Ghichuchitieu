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

    suspend fun saveSharedTransferPair(
        fromWallet: Wallet,
        toWallet: Wallet,
        writePair: suspend () -> Pair<Long, Long>,
    ): Pair<Long, Long>

    suspend fun enqueueSharedTransactionInTransaction(
        wallet: Wallet,
        transactionId: Long,
    )

    fun scheduleSync()

    suspend fun retryTransactionSync(wallet: Wallet, transactionId: Long): Boolean

    suspend fun deleteSharedTransaction(
        wallet: Wallet,
        txId: Long,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): Boolean

    suspend fun deleteSharedTransactionInTransaction(
        wallet: Wallet,
        txId: Long,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): Boolean
}
