package com.notepay.domain.repository

import com.notepay.domain.model.Wallet
import com.notepay.domain.money.Money
import kotlinx.coroutines.flow.Flow

interface WalletRepository {
    fun observeAll(): Flow<List<Wallet>>
    fun observeNonArchived(): Flow<List<Wallet>>
    fun observeActive(): Flow<Wallet?>
    suspend fun getById(id: Long): Wallet?
    suspend fun upsert(wallet: Wallet): Long
    suspend fun upsertAndSetActive(wallet: Wallet): Long {
        val id = upsert(wallet)
        setActive(if (wallet.id != 0L) wallet.id else id)
        return id
    }
    /** Adjust a personal investment/savings wallet to the target without changing ledger rows. */
    suspend fun adjustPersonalBalance(walletId: Long, expectedCurrencyCode: String, targetBalance: Money)
    suspend fun delete(id: Long)
    suspend fun setArchived(id: Long, isArchived: Boolean)
    suspend fun setActive(id: Long)
}
