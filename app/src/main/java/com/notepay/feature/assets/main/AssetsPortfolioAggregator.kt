package com.notepay.feature.assets.main

import com.notepay.data.remote.CurrencyRateSnapshot
import com.notepay.domain.model.CurrencyConverter
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.model.Wallet
import com.notepay.domain.model.WalletStats
import com.notepay.domain.money.Money
import com.notepay.domain.usecase.debt.DebtSummary
import java.math.BigDecimal
import kotlin.math.abs

/**
 * Pure aggregation functions transforming raw wallets, stats, transactions, and debt summaries
 * into [WalletAssetItem] and [AssetsUiState] snapshots.
 */
internal object AssetsPortfolioAggregator {

    fun buildWalletItems(
        wallets: List<Wallet>,
        walletStats: List<WalletStats>,
        rates: Map<String, BigDecimal>?,
    ): List<WalletAssetItem> {
        val statsByWallet = walletStats.associateBy { it.walletId }
        return wallets.map { wallet ->
            val stats = statsByWallet[wallet.id]
            val netBalance = wallet.initialBalance +
                (stats?.allTimeIncome ?: Money.ZERO) -
                (stats?.allTimeExpense ?: Money.ZERO)
            val convertedCents = CurrencyConverter.convertToVndCents(
                amountCents = netBalance.amountInCents,
                fromCurrency = wallet.currencyCode,
                rates = rates,
            )
            WalletAssetItem(
                wallet = wallet,
                balance = netBalance,
                convertedBalanceVnd = Money(convertedCents),
                monthlyIncome = stats?.currentMonthIncome ?: Money.ZERO,
                monthlyExpense = stats?.currentMonthExpense ?: Money.ZERO,
                transactionCount = stats?.txCount ?: 0,
            )
        }
    }

    fun buildAssetsState(
        wallets: List<Wallet>,
        walletStats: List<WalletStats>,
        nonTransferTxs: List<Transaction>,
        debtSummary: DebtSummary,
        allocationMode: AllocationMode,
        adjustWallet: WalletBalanceAdjustmentTarget?,
        ratesSnapshot: CurrencyRateSnapshot?,
    ): AssetsUiState {
        val rates = ratesSnapshot?.rates
        val allItems = buildWalletItems(wallets, walletStats, rates)
        val activeItems = allItems.filter { !it.wallet.isArchived }
        val archivedItems = allItems.filter { it.wallet.isArchived }

        val includedItems = activeItems.filter { it.wallet.includeInTotalBalance }
        val includedWalletIds = includedItems.mapTo(hashSetOf()) { it.wallet.id }

        val positiveAssetCents = includedItems
            .filter { it.wallet.isAsset && it.convertedBalanceVnd.amountInCents > 0L }
            .sumOf { it.convertedBalanceVnd.amountInCents }

        val signedAssetCents = includedItems
            .filter { it.wallet.isAsset }
            .sumOf { it.convertedBalanceVnd.amountInCents }

        val liabilityOverpaymentSurplusCents = includedItems
            .filter { it.wallet.isLiability && it.convertedBalanceVnd.amountInCents > 0L }
            .sumOf { it.convertedBalanceVnd.amountInCents }

        val totalAssetsCents = positiveAssetCents + liabilityOverpaymentSurplusCents

        val totalLiabilityDebtVnd = includedItems
            .filter { it.wallet.isLiability }
            .sumOf { liabilityDebtCents(it) }

        val totalLiabilitiesCents = totalLiabilityDebtVnd + debtSummary.totalToPay.amountInCents
        val totalNetWorth = Money(signedAssetCents + liabilityOverpaymentSurplusCents - totalLiabilitiesCents)

        val assetItems = computeAssetItems(activeItems, positiveAssetCents)
        val liabilityItems = computeLiabilityItems(activeItems, totalLiabilityDebtVnd)
        val walletCurrencyById = wallets.associate { it.id to it.currencyCode }
        val netWorthChangePercentage = computeNetWorthChangePercentage(
            nonTransferTxs = nonTransferTxs,
            includedWalletIds = includedWalletIds,
            walletCurrencyById = walletCurrencyById,
            rates = rates,
            totalNetWorth = totalNetWorth,
        )

        return AssetsUiState(
            totalNetWorth = totalNetWorth,
            totalAssetsVnd = Money(totalAssetsCents),
            totalLiabilitiesVnd = Money(totalLiabilitiesCents),
            assetCount = includedItems.count { it.wallet.isAsset },
            liabilityCount = includedItems.count { it.wallet.isLiability },
            wallets = activeItems,
            assetWallets = assetItems,
            liabilityWallets = liabilityItems,
            archivedWallets = archivedItems,
            isLoading = false,
            allocationMode = allocationMode,
            allocationItems = buildAllocation(includedItems, allocationMode, rates),
            netWorthChangePercentage = netWorthChangePercentage,
            debtSummary = debtSummary,
            hasForeignCurrency = wallets.any { !it.currencyCode.equals("VND", ignoreCase = true) },
            ratesLastUpdated = ratesSnapshot?.lastUpdatedUtc?.takeIf { it.isNotBlank() },
            adjustBalanceWallet = adjustWallet,
            excludedWalletCount = activeItems.size - includedItems.size,
        )
    }

    private fun computeAssetItems(
        activeItems: List<WalletAssetItem>,
        totalPositiveAssetVnd: Long,
    ): List<WalletAssetItem> = activeItems
        .filter { it.wallet.isAsset }
        .map { item ->
            val pct = if (
                item.wallet.includeInTotalBalance &&
                totalPositiveAssetVnd > 0L &&
                item.convertedBalanceVnd.amountInCents > 0L
            ) {
                item.convertedBalanceVnd.amountInCents.toFloat() / totalPositiveAssetVnd.toFloat()
            } else {
                0f
            }
            item.copy(groupPercentage = pct)
        }

    private fun computeLiabilityItems(
        activeItems: List<WalletAssetItem>,
        totalLiabilityDebtVnd: Long,
    ): List<WalletAssetItem> = activeItems
        .filter { it.wallet.isLiability }
        .map { item ->
            val debt = liabilityDebtCents(item)
            val pct = if (item.wallet.includeInTotalBalance && totalLiabilityDebtVnd > 0L && debt > 0L) {
                debt.toFloat() / totalLiabilityDebtVnd.toFloat()
            } else {
                0f
            }
            item.copy(groupPercentage = pct)
        }

    private fun liabilityDebtCents(item: WalletAssetItem): Long {
        val raw = item.convertedBalanceVnd.amountInCents
        return (-raw).coerceAtLeast(0L)
    }

    private fun computeNetWorthChangePercentage(
        nonTransferTxs: List<Transaction>,
        includedWalletIds: Set<Long>,
        walletCurrencyById: Map<Long, String>,
        rates: Map<String, BigDecimal>?,
        totalNetWorth: Money,
    ): Float? {
        val netFlowCents = nonTransferTxs
            .filter { it.walletId in includedWalletIds }
            .fold(0L) { acc, tx ->
                val currency = walletCurrencyById[tx.walletId] ?: "VND"
                val vndCents = CurrencyConverter.convertToVndCents(
                    amountCents = tx.amount.amountInCents,
                    fromCurrency = currency,
                    rates = rates,
                )
                when (tx.type) {
                    TransactionType.INCOME -> acc + vndCents
                    TransactionType.EXPENSE -> acc - vndCents
                }
            }
        val startBalanceCents = totalNetWorth.amountInCents - netFlowCents
        return if (startBalanceCents != 0L) {
            (netFlowCents.toDouble() / abs(startBalanceCents.toDouble()) * 100.0).toFloat()
        } else {
            null
        }
    }
}
