package com.notepay.data.remote.supabase

import com.notepay.data.remote.supabase.dto.RemoteSharedTransactionDto

interface SharedTransactionRemoteGateway {
    val isAvailable: Boolean

    suspend fun upsertTransaction(payload: RemoteSharedTransactionDto): RemoteSharedTransactionDto

    suspend fun fetchTransactions(walletRemoteId: String): List<RemoteSharedTransactionDto>

    suspend fun fetchTransactions(
        walletRemoteId: String,
        @Suppress("UnusedParameter") updatedAfterIso: String? = null,
        @Suppress("UnusedParameter") offset: Long = 0L,
        @Suppress("UnusedParameter") limit: Long = DEFAULT_PAGE_SIZE,
    ): List<RemoteSharedTransactionDto> = fetchTransactions(walletRemoteId)

    companion object {
        const val DEFAULT_PAGE_SIZE = 200L
    }
}
