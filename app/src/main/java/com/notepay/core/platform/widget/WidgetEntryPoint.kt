package com.notepay.core.platform.widget

import com.notepay.data.local.DatabaseReadiness
import com.notepay.data.local.LocalWidgetLedger
import com.notepay.data.datastore.AppSettingsDataStore
import com.notepay.data.datastore.BudgetSettingsStore
import com.notepay.data.remote.CurrencyRateRepository
import com.notepay.domain.repository.TransactionRepository
import com.notepay.domain.repository.WalletRepository
import com.notepay.domain.usecase.GetMonthlySummaryUseCase
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@EntryPoint
@InstallIn(SingletonComponent::class)
interface WidgetEntryPoint {
    fun databaseReadiness(): DatabaseReadiness
    fun localWidgetLedger(): LocalWidgetLedger
    fun transactionRepository(): TransactionRepository
    fun walletRepository(): WalletRepository
    fun budgetSettingsStore(): BudgetSettingsStore
    fun getMonthlySummaryUseCase(): GetMonthlySummaryUseCase
    fun appSettingsDataStore(): AppSettingsDataStore
    fun currencyRateRepository(): CurrencyRateRepository
}
