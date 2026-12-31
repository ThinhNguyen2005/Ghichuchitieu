package com.notepay.data.repository

import com.notepay.data.local.ScopedWalletAccess
import com.notepay.data.mapper.WalletMapper
import com.notepay.di.IoDispatcher
import com.notepay.domain.model.Wallet
import com.notepay.domain.money.Money
import com.notepay.domain.repository.WalletRepository
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

@Singleton
class WalletRepositoryImpl @Inject constructor(
    private val access: ScopedWalletAccess,
    private val mapper: WalletMapper,
    @param:IoDispatcher private val dispatcher: CoroutineDispatcher,
) : WalletRepository {
    override fun observeAll(): Flow<List<Wallet>> =
        access.observeAll().map { rows -> rows.map(mapper::toDomain) }.flowOn(dispatcher)

    override fun observeNonArchived(): Flow<List<Wallet>> =
        access.observeAll().map { rows -> rows.filterNot { it.isArchived }.map(mapper::toDomain) }.flowOn(dispatcher)

    override fun observeActive(): Flow<Wallet?> =
        access.observeAll().map { rows ->
            val selected=rows.firstOrNull { it.scopeKey!="LOCAL" && it.isActive && !it.isArchived }
                ?: rows.firstOrNull { it.scopeKey=="LOCAL" && it.isActive && !it.isArchived }
                ?: rows.firstOrNull { it.scopeKey=="LOCAL" && !it.isArchived }
                ?: rows.firstOrNull { !it.isArchived }
            selected?.let(mapper::toDomain)
        }
            .flowOn(dispatcher)

    override suspend fun getById(id: Long): Wallet? = access.getById(id)?.let(mapper::toDomain)

    override suspend fun upsert(wallet: Wallet): Long = access.upsertLocal(mapper.toEntity(wallet))

    override suspend fun upsertAndSetActive(wallet: Wallet): Long = access.upsertLocalAndSetActive(mapper.toEntity(wallet))

    override suspend fun adjustPersonalBalance(walletId: Long, expectedCurrencyCode: String, targetBalance: Money) =
        access.adjustPersonalBalance(walletId, expectedCurrencyCode, targetBalance)

    override suspend fun delete(id: Long) = access.deleteLocal(id)

    override suspend fun setArchived(id: Long, isArchived: Boolean) = access.archive(id, isArchived)

    override suspend fun setActive(id: Long) = access.setActive(id)
}
