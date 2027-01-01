package com.notepay.data.repository

import androidx.room.withTransaction
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.dao.TransactionDao
import com.notepay.data.local.dao.WalletDao
import com.notepay.data.mapper.WalletMapper
import com.notepay.di.IoDispatcher
import com.notepay.domain.model.SyncStatus
import com.notepay.domain.model.TransactionType
import com.notepay.domain.model.Wallet
import com.notepay.domain.model.WalletType
import com.notepay.domain.money.Money
import com.notepay.domain.model.ReconciledTransactionException
import com.notepay.domain.repository.SharedWalletCurrencyConflictException
import com.notepay.domain.repository.WalletReferencedByDebtException
import com.notepay.domain.repository.WalletRepository
import com.notepay.domain.shared.SharedWalletPermissionDeniedException
import com.notepay.domain.shared.SharedWalletPermissionGuard
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import java.math.BigDecimal
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class WalletRepositoryImpl @Inject constructor(
    private val dao: WalletDao,
    private val transactionDao: TransactionDao,
    private val database: NotePayDatabase,
    private val mapper: WalletMapper,
    @param:IoDispatcher private val dispatcher: CoroutineDispatcher,
) : WalletRepository {

    override fun observeAll(): Flow<List<Wallet>> =
        dao.observeAll().map { list -> list.map(mapper::toDomain) }.flowOn(dispatcher)

    override fun observeNonArchived(): Flow<List<Wallet>> =
        dao.observeNonArchived().map { list -> list.map(mapper::toDomain) }.flowOn(dispatcher)

    override fun observeActive(): Flow<Wallet?> =
        dao.observeActive().map { entity -> entity?.let(mapper::toDomain) }.flowOn(dispatcher)

    override suspend fun getById(id: Long): Wallet? =
        dao.getById(id)?.let(mapper::toDomain)

    override suspend fun upsert(wallet: Wallet): Long = database.withTransaction {
        val existing = dao.getById(wallet.id)
        if (existing?.isShared == true && existing.syncStatus == SyncStatus.FAILED.name) {
            throw SharedWalletCurrencyConflictException()
        }
        if (existing != null && changesReconciliationScope(mapper.toDomain(existing), wallet) &&
            database.billSplitDao().hasReconciliationForWallet(wallet.id)
        ) {
            throw ReconciledTransactionException()
        }
        dao.upsert(mapper.toEntity(wallet))
    }

    override suspend fun adjustPersonalBalance(
        walletId: Long,
        expectedCurrencyCode: String,
        targetBalance: Money,
    ) {
        database.withTransaction {
            val wallet = requireNotNull(dao.getById(walletId)) { "Wallet is unavailable" }
            require(!wallet.isShared && wallet.remoteId == null && wallet.syncStatus == SyncStatus.LOCAL_ONLY.name) {
                "Balance adjustment requires a personal local wallet"
            }
            require(!wallet.isArchived) { "Archived wallet cannot be adjusted" }
            val type = WalletType.fromString(wallet.walletType, wallet.iconKey)
            require(type.isInvestment || type == WalletType.SAVINGS) { "Wallet does not support balance adjustment" }
            require(wallet.currencyCode.equals(expectedCurrencyCode, ignoreCase = true)) { "Wallet currency changed" }

            // Do not use a possibly stale UI snapshot or overflowing SQLite/Long SUM.
            // Exact intermediate values can exceed Long even when the final balance is valid.
            val netLedger = transactionDao.getBalanceEntries(walletId).fold(BigDecimal.ZERO) { net, entry ->
                require(entry.amountCents > 0L) { "Invalid ledger amount" }
                val amount = BigDecimal.valueOf(entry.amountCents)
                when (entry.type) {
                    TransactionType.INCOME.name -> net.add(amount)
                    TransactionType.EXPENSE.name -> net.subtract(amount)
                    else -> throw IllegalArgumentException("Invalid ledger transaction type")
                }
            }
            val adjustedInitial = BigDecimal.valueOf(targetBalance.amountInCents)
                .subtract(netLedger)
                .longValueExact()
            check(dao.updateInitialBalance(walletId, adjustedInitial) == 1)
        }
    }

    private fun changesReconciliationScope(existing: Wallet, incoming: Wallet): Boolean {
        val currencyChanged = existing.currencyCode != incoming.currencyCode
        val cloudChanged = existing.isShared != incoming.isShared || existing.remoteId != incoming.remoteId ||
            existing.syncStatus != incoming.syncStatus
        return currencyChanged || cloudChanged
    }

    override suspend fun delete(id: Long) {
        database.withTransaction {
            val wallet = dao.getById(id)?.let(mapper::toDomain)
            if (wallet != null && !SharedWalletPermissionGuard.canDeleteWallet(wallet)) {
                throw SharedWalletPermissionDeniedException("Only shared wallet OWNER can delete it")
            }
            requireNoFinancialLinks(id)
            dao.delete(id)
        }
    }

    private suspend fun requireNoFinancialLinks(id: Long) {
        require(!transactionDao.hasInternalTransfer(id)) {
            "Cannot delete a wallet containing internal transfer entries"
        }
        if (database.billSplitDao().hasReconciliationForWallet(id)) {
            throw ReconciledTransactionException()
        }
        if (dao.hasDebtReferences(id)) throw WalletReferencedByDebtException()
    }

    override suspend fun setArchived(id: Long, isArchived: Boolean) {
        database.withTransaction {
            if (isArchived) {
                val current = dao.getById(id)
                if (current?.isActive == true) {
                    dao.clearActive()
                    val fallback = dao.getAll().firstOrNull { it.id != id && !it.isArchived }
                    if (fallback != null) {
                        dao.setActive(fallback.id)
                    }
                }
            }
            dao.setArchived(id, isArchived)
        }
    }

    override suspend fun setActive(id: Long) = dao.setActiveExclusive(id)
}
