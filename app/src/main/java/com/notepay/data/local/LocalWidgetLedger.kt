package com.notepay.data.local

import com.notepay.data.mapper.TransactionMapper
import com.notepay.data.mapper.WalletMapper
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.Wallet
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Instant

@Singleton
class LocalWidgetLedger @Inject constructor(
    private val database: NotePayDatabase,
    private val authority: LedgerAuthority,
    private val transactions: TransactionMapper,
    private val wallets: WalletMapper,
) {
    data class Snapshot(val wallets: List<Wallet>, val transactions: List<Transaction>, val dates: List<Instant>)

    fun currentPermit(): LedgerAuthority.Permit? = authority.permit.value

    suspend fun read(permit: LedgerAuthority.Permit, start: Long, end: Long): Snapshot = authority.transact(permit) {
        val dao=database.scopedLedgerDao()
        Snapshot(
            dao.getWallets(null).map(wallets::toDomain),
            dao.getTransactionsInRange(null,start,end).map(transactions::toDomain),
            dao.getDates(null).map { Instant.fromEpochMilliseconds(it) },
        )
    }
}
