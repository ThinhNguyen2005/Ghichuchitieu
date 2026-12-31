package com.notepay.data.local

import com.notepay.data.local.entity.WalletEntity
import com.notepay.domain.model.TransactionType
import com.notepay.domain.model.WalletType
import com.notepay.domain.money.Money
import java.math.BigDecimal
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.transform

/**
 * Single current-lease access path for wallet views and local-wallet mutations.
 * Closed view emits no finance. A separate readiness state must distinguish
 * storage lock/recovery from a genuine empty ledger.
 */
@Singleton
class ScopedWalletAccess @Inject constructor(
    private val database: NotePayDatabase,
    private val authority: LedgerAuthority,
) {
    private val dao get() = database.scopedLedgerDao()

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeAll(): Flow<List<WalletEntity>> = authority.permit.flatMapLatest { permit ->
        if (permit == null) flowOf(emptyList()) else dao.observeWallets(permit.accountScope).transform { rows ->
            // Avoid publishing the old lease after a boundary even if Room emitted before cancellation.
            if (authority.permit.value === permit) emit(rows)
        }
    }

    suspend fun getById(id: Long): WalletEntity? {
        val current = authority.permit.value ?: return null
        return authority.transact(current) { dao.getWallet(current.accountScope, id) }
    }

    suspend fun upsertLocal(incoming: WalletEntity): Long {
        require(!incoming.isShared && incoming.remoteId == null && incoming.sharedRole == null &&
            incoming.syncStatus == "LOCAL_ONLY") { "Shared wallet modification requires verified actor" }
        val current = checkNotNull(authority.permit.value) { "Ledger unavailable" }
        return authority.transact(current) {
            val local = incoming.copy(scopeKey = "LOCAL")
            if (incoming.id == 0L) dao.insertWallet(local)
            else {
                val existing = checkNotNull(dao.getWallet(null, incoming.id)) { "Local wallet not found" }
                require(existing.scopeKey == "LOCAL")
                if (existing.currencyCode != local.currencyCode &&
                    (database.billSplitDao().hasReconciliationForWallet(existing.id) || dao.hasDebtWalletLink(existing.id))
                ) throw com.notepay.domain.model.ReconciledTransactionException()
                check(dao.updateWallet(local) == 1)
                incoming.id
            }
        }
    }

    suspend fun adjustPersonalBalance(walletId: Long, expectedCurrencyCode: String, targetBalance: Money) {
        val current = checkNotNull(authority.permit.value) { "Ledger unavailable" }
        authority.transact(current) {
            val wallet = requireNotNull(dao.getWallet(null, walletId)) { "Wallet is unavailable" }
            require(!wallet.isArchived) { "Archived wallet cannot be adjusted" }
            val type = WalletType.valueOf(wallet.walletType)
            require(type.isInvestment || type == WalletType.SAVINGS) { "Wallet does not support balance adjustment" }
            require(wallet.currencyCode.equals(expectedCurrencyCode, ignoreCase = true)) { "Wallet currency changed" }
            require(!dao.hasUnownedBalanceEntries(walletId)) { "Wallet contains unverified financial history" }

            // Compute from current authorized ledger, include both transfer legs,
            // exclude tombstones. Exact intermediate totals can exceed Long.
            val netLedger = dao.getLocalBalanceEntries(walletId).fold(BigDecimal.ZERO) { net, entry ->
                require(entry.amountCents > 0L) { "Invalid ledger amount" }
                val amount = BigDecimal.valueOf(entry.amountCents)
                when (entry.type) {
                    TransactionType.INCOME.name -> net.add(amount)
                    TransactionType.EXPENSE.name -> net.subtract(amount)
                    else -> throw IllegalArgumentException("Invalid ledger transaction type")
                }
            }
            val adjustedInitial = BigDecimal.valueOf(targetBalance.amountInCents)
                .subtract(netLedger).longValueExact()
            check(dao.updateLocalInitialBalance(walletId, adjustedInitial) == 1)
        }
    }

    suspend fun upsertLocalAndSetActive(incoming: WalletEntity): Long {
        val current = checkNotNull(authority.permit.value) { "Ledger unavailable" }
        return authority.transact(current) {
            val id = upsertLocal(incoming)
            setActive(id)
            id
        }
    }

    suspend fun setActive(id: Long) {
        val current = checkNotNull(authority.permit.value) { "Ledger unavailable" }
        authority.transact(current) {
            val wallet=checkNotNull(dao.getWallet(current.accountScope,id)) { "Wallet unavailable" }
            if (wallet.scopeKey=="LOCAL") {
                dao.clearOwnedActive("LOCAL")
                current.accountScope?.let { dao.clearOwnedActive(it) }
            } else {
                // Selecting a shared wallet must not erase the device-local fallback.
                dao.clearOwnedActive(wallet.scopeKey)
            }
            check(dao.setOwnedActive(id,wallet.scopeKey)==1)
        }
    }

    suspend fun archive(id: Long, archived: Boolean) {
        val current = checkNotNull(authority.permit.value) { "Ledger unavailable" }
        authority.transact(current) {
            val existing=checkNotNull(dao.getWallet(current.accountScope,id)) { "Wallet unavailable" }
            check(dao.setOwnedArchived(id,existing.scopeKey,archived)==1)
            if (archived && existing.isActive) {
                dao.clearOwnedActive(existing.scopeKey)
                if (existing.scopeKey=="LOCAL") {
                    val next=dao.getWallets(null).firstOrNull { it.id!=id && !it.isArchived }
                    if (next!=null) check(dao.setOwnedActive(next.id,next.scopeKey)==1)
                }
            }
        }
    }

    suspend fun deleteLocal(id: Long) {
        val current = checkNotNull(authority.permit.value) { "Ledger unavailable" }
        authority.transact(current) {
            checkNotNull(dao.getWallet(null, id)) { "Local wallet not found" }
            // Preserve typed reconciliation feedback and refuse every form of
            // financial history rather than cascading rows on wallet removal.
            if (database.billSplitDao().hasReconciliationForWallet(id)) {
                throw com.notepay.domain.model.ReconciledTransactionException()
            }
            require(dao.deleteEmptyLocalWallet(id) == 1) { "Wallet contains financial history; archive instead" }
        }
    }
}
