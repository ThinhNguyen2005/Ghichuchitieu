package com.notepay.data.local

import com.notepay.data.mapper.TransactionMapper
import com.notepay.data.mapper.WalletMapper
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.Wallet
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf

/** Report rows and their wallet labels always come from one scoped Room transaction. */
@Singleton
class ScopedReportLedger @Inject constructor(
    private val database: NotePayDatabase,
    private val authority: LedgerAuthority,
    private val transactionMapper: TransactionMapper,
    private val walletMapper: WalletMapper,
) {
    data class Snapshot(val transactions: List<Transaction>, val wallets: List<Wallet>)

    fun currentPermit(): LedgerAuthority.Permit? = authority.permit.value

    fun isCurrent(permit: LedgerAuthority.Permit?): Boolean =
        permit != null && authority.permit.value === permit

    suspend fun read(permit: LedgerAuthority.Permit): Snapshot = authority.transact(permit) {
        val dao = database.scopedLedgerDao()
        Snapshot(
            transactions = dao.getTransactionsInRange(permit.accountScope, Long.MIN_VALUE, Long.MAX_VALUE)
                .map(transactionMapper::toDomain),
            wallets = dao.getWallets(permit.accountScope).map(walletMapper::toDomain),
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observe(origin: LedgerAuthority.Permit?): Flow<Snapshot?> =
        authority.permit.flatMapLatest { current ->
            if (origin == null || current !== origin) flowOf(null)
            else {
                val dao = database.scopedLedgerDao()
                // These two Room streams are invalidation triggers, not independently combined financial data.
                combine(dao.observeTransactions(origin.accountScope), dao.observeWallets(origin.accountScope)) { _, _ ->
                    val snapshot: Snapshot? = read(origin)
                    snapshot
                }.catch { error ->
                    if (error is CancellationException) throw error
                    emit(null)
                }
            }
        }.buffer(0)

    /**
     * Destination IO is outside a Room transaction. Serialize it with restore/open and recheck
     * the exact permit after acquiring the fence, so a callback queued under A cannot publish as B.
     * A provider write already started at the authorized A boundary may not be physically reversible;
     * no replacement ledger is admitted during publication and stale success/grant is suppressed.
     */
    suspend fun <T> publish(origin: LedgerAuthority.Permit, action: suspend () -> T): T =
        authority.withOrigin(origin) {
            authority.withPortableReadExclusive {
                authority.requireCurrent(origin)
                action().also { authority.requireCurrent(origin) }
            }
        }
}
