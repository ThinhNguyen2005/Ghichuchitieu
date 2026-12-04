package com.notepay.feature.assets.main

import com.google.common.truth.Truth.assertThat
import com.notepay.data.remote.CurrencyRateSnapshot
import com.notepay.domain.model.AccountNature
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.model.Wallet
import com.notepay.domain.model.WalletStats
import com.notepay.domain.model.WalletType
import com.notepay.domain.money.Money
import com.notepay.domain.usecase.debt.DebtSummary
import com.notepay.domain.model.Category
import kotlin.time.Instant
import org.junit.Test
import java.math.BigDecimal

class AssetsPortfolioAggregatorTest {

    @Test
    fun `buildAssetsState excludes archived wallets converts FX and computes net worth`() {
        val vndWallet = Wallet(
            id = 1L,
            name = "VND Cash",
            initialBalance = Money.fromMajorUnit(5_000_000L),
            iconKey = "cash",
            colorKey = "primary",
            nature = AccountNature.ASSET,
            type = WalletType.CASH,
            currencyCode = "VND",
        )
        val usdWallet = Wallet(
            id = 2L,
            name = "USD Savings",
            initialBalance = Money(10_000L), // $100.00
            iconKey = "bank",
            colorKey = "primary",
            nature = AccountNature.ASSET,
            type = WalletType.BANK,
            currencyCode = "USD",
        )
        val archivedWallet = Wallet(
            id = 3L,
            name = "Archived",
            initialBalance = Money.fromMajorUnit(9_000_000L),
            iconKey = "cash",
            colorKey = "primary",
            isArchived = true,
        )
        val liabilityWallet = Wallet(
            id = 4L,
            name = "Credit",
            initialBalance = Money(-1_000_000_00L),
            iconKey = "card",
            colorKey = "primary",
            nature = AccountNature.LIABILITY,
            type = WalletType.CREDIT_CARD,
        )
        val rates = CurrencyRateSnapshot(
            baseCode = "VND",
            rates = mapOf("VND" to BigDecimal.ONE, "USD" to BigDecimal("0.00004")),
            lastUpdatedUtc = "2026-12-03",
            nextUpdateEpochSeconds = 0L,
        )
        val stats = listOf(
            WalletStats(
                walletId = 1L,
                allTimeIncome = Money.fromMajorUnit(1_000_000L),
                allTimeExpense = Money.fromMajorUnit(500_000L),
                currentMonthIncome = Money.fromMajorUnit(1_000_000L),
                currentMonthExpense = Money.fromMajorUnit(500_000L),
                txCount = 2,
            ),
        )
        val txs = listOf(
            Transaction(
                id = 10L,
                amount = Money.fromMajorUnit(500_000L),
                type = TransactionType.INCOME,
                category = Category.SALARY,
                note = "Salary",
                walletId = 1L,
                occurredAt = Instant.fromEpochMilliseconds(1_000L),
            ),
        )
        val debt = DebtSummary(
            totalToCollect = Money.ZERO,
            totalToPay = Money.fromMajorUnit(500_000L),
            netBalance = Money(-500_000_00L),
            activeDebtsCount = 1,
            overdueCount = 0,
            dueTodayCount = 0,
        )

        val state = AssetsPortfolioAggregator.buildAssetsState(
            wallets = listOf(vndWallet, usdWallet, archivedWallet, liabilityWallet),
            walletStats = stats,
            nonTransferTxs = txs,
            debtSummary = debt,
            allocationMode = AllocationMode.ASSET,
            adjustWallet = null,
            ratesSnapshot = rates,
        )

        assertThat(state.isLoading).isFalse()
        assertThat(state.archivedWallets).hasSize(1)
        assertThat(state.wallets).hasSize(3)
        // VND wallet = 5.5M, USD $100 @ 25,000 = 2.5M -> Total Assets = 8.0M
        assertThat(state.totalAssetsVnd).isEqualTo(Money.fromMajorUnit(8_000_000L))
        // Credit 1.0M + Debt 0.5M = 1.5M
        assertThat(state.totalLiabilitiesVnd).isEqualTo(Money.fromMajorUnit(1_500_000L))
        assertThat(state.totalNetWorth).isEqualTo(Money.fromMajorUnit(6_500_000L))
        assertThat(state.hasForeignCurrency).isTrue()
        assertThat(state.ratesLastUpdated).isEqualTo("2026-12-03")
    }

    @Test
    fun `buildAssetsState skips wallets excluded from total balance and tracks excludedWalletCount`() {
        val includedWallet = Wallet(
            id = 1L,
            name = "Included Cash",
            initialBalance = Money.fromMajorUnit(3_000_000L),
            iconKey = "cash",
            colorKey = "primary",
            nature = AccountNature.ASSET,
            type = WalletType.CASH,
            includeInTotalBalance = true,
        )
        val excludedAsset = Wallet(
            id = 2L,
            name = "Hidden Stash",
            initialBalance = Money.fromMajorUnit(7_000_000L),
            iconKey = "bank",
            colorKey = "primary",
            nature = AccountNature.ASSET,
            type = WalletType.BANK,
            includeInTotalBalance = false,
        )
        val excludedLiability = Wallet(
            id = 3L,
            name = "Company Card",
            initialBalance = Money(-2_000_000_00L),
            iconKey = "card",
            colorKey = "primary",
            nature = AccountNature.LIABILITY,
            type = WalletType.CREDIT_CARD,
            includeInTotalBalance = false,
        )

        val state = AssetsPortfolioAggregator.buildAssetsState(
            wallets = listOf(includedWallet, excludedAsset, excludedLiability),
            walletStats = emptyList(),
            nonTransferTxs = emptyList(),
            debtSummary = emptyDebtSummary(),
            allocationMode = AllocationMode.ASSET,
            adjustWallet = null,
            ratesSnapshot = null,
        )

        assertThat(state.excludedWalletCount).isEqualTo(2)
        assertThat(state.wallets).hasSize(3)
        assertThat(state.assetCount).isEqualTo(1)
        assertThat(state.liabilityCount).isEqualTo(0)
        assertThat(state.totalAssetsVnd).isEqualTo(Money.fromMajorUnit(3_000_000L))
        assertThat(state.totalLiabilitiesVnd).isEqualTo(Money.ZERO)
        assertThat(state.totalNetWorth).isEqualTo(Money.fromMajorUnit(3_000_000L))
        assertThat(state.allocationItems.map { it.walletId }).containsExactly(1L)
        assertThat(state.assetWallets.first { it.wallet.id == 2L }.groupPercentage).isEqualTo(0f)
        assertThat(state.liabilityWallets.first { it.wallet.id == 3L }.groupPercentage).isEqualTo(0f)
    }

    @Test
    fun `buildAssetsState returns null netWorthChangePercentage when startBalance is zero`() {
        val freshWallet = Wallet(
            id = 1L,
            name = "New Wallet",
            initialBalance = Money.ZERO,
            iconKey = "cash",
            colorKey = "primary",
        )
        val stats = listOf(
            WalletStats(
                walletId = 1L,
                allTimeIncome = Money.fromMajorUnit(500_000L),
                allTimeExpense = Money.ZERO,
                currentMonthIncome = Money.fromMajorUnit(500_000L),
                currentMonthExpense = Money.ZERO,
                txCount = 1,
            ),
        )
        val txs = listOf(
            Transaction(
                id = 1L,
                amount = Money.fromMajorUnit(500_000L),
                type = TransactionType.INCOME,
                category = Category.SALARY,
                note = "First deposit",
                walletId = 1L,
                occurredAt = Instant.fromEpochMilliseconds(1_000L),
            ),
        )

        val state = AssetsPortfolioAggregator.buildAssetsState(
            wallets = listOf(freshWallet),
            walletStats = stats,
            nonTransferTxs = txs,
            debtSummary = emptyDebtSummary(),
            allocationMode = AllocationMode.ASSET,
            adjustWallet = null,
            ratesSnapshot = null,
        )

        assertThat(state.totalNetWorth).isEqualTo(Money.fromMajorUnit(500_000L))
        assertThat(state.netWorthChangePercentage).isNull()
    }

    @Test
    fun `buildAssetsState computes asset and liability allocations accurately`() {
        val cashWallet = Wallet(
            id = 1L,
            name = "Cash",
            initialBalance = Money.fromMajorUnit(3_000_000L),
            iconKey = "cash",
            colorKey = "primary",
            nature = AccountNature.ASSET,
            type = WalletType.CASH,
        )
        val bankWallet = Wallet(
            id = 2L,
            name = "Bank",
            initialBalance = Money.fromMajorUnit(1_000_000L),
            iconKey = "bank",
            colorKey = "primary",
            nature = AccountNature.ASSET,
            type = WalletType.BANK,
        )
        val creditCard = Wallet(
            id = 3L,
            name = "Visa",
            initialBalance = Money(-3_000_000_00L),
            iconKey = "card",
            colorKey = "primary",
            nature = AccountNature.LIABILITY,
            type = WalletType.CREDIT_CARD,
        )
        val loanWallet = Wallet(
            id = 4L,
            name = "Car Loan",
            initialBalance = Money(-1_000_000_00L),
            iconKey = "loan",
            colorKey = "primary",
            nature = AccountNature.LIABILITY,
            type = WalletType.LOAN,
        )
        val wallets = listOf(cashWallet, bankWallet, creditCard, loanWallet)

        val assetState = AssetsPortfolioAggregator.buildAssetsState(
            wallets = wallets,
            walletStats = emptyList(),
            nonTransferTxs = emptyList(),
            debtSummary = emptyDebtSummary(),
            allocationMode = AllocationMode.ASSET,
            adjustWallet = null,
            ratesSnapshot = null,
        )
        assertThat(assetState.allocationMode).isEqualTo(AllocationMode.ASSET)
        assertThat(assetState.allocationItems.map { it.walletId }).containsExactly(1L, 2L).inOrder()
        assertThat(assetState.allocationItems[0].percentage).isWithin(0.001f).of(0.75f)
        assertThat(assetState.allocationItems[1].percentage).isWithin(0.001f).of(0.25f)

        val liabilityState = AssetsPortfolioAggregator.buildAssetsState(
            wallets = wallets,
            walletStats = emptyList(),
            nonTransferTxs = emptyList(),
            debtSummary = emptyDebtSummary(),
            allocationMode = AllocationMode.LIABILITY,
            adjustWallet = null,
            ratesSnapshot = null,
        )
        assertThat(liabilityState.allocationMode).isEqualTo(AllocationMode.LIABILITY)
        assertThat(liabilityState.allocationItems.map { it.walletId }).containsExactly(3L, 4L).inOrder()
        assertThat(liabilityState.allocationItems[0].percentage).isWithin(0.001f).of(0.75f)
        assertThat(liabilityState.allocationItems[1].percentage).isWithin(0.001f).of(0.25f)
        assertThat(liabilityState.liabilityWallets.first { it.wallet.id == 3L }.groupPercentage)
            .isWithin(0.001f).of(0.75f)
        assertThat(liabilityState.liabilityWallets.first { it.wallet.id == 4L }.groupPercentage)
            .isWithin(0.001f).of(0.25f)
    }

    @Test
    fun `buildAssetsState treats overpaid credit card surplus as asset not liability`() {
        val cashWallet = Wallet(
            id = 1L,
            name = "Cash",
            initialBalance = Money.fromMajorUnit(5_000_000L),
            iconKey = "cash",
            colorKey = "primary",
            nature = AccountNature.ASSET,
            type = WalletType.CASH,
        )
        val overpaidCard = Wallet(
            id = 2L,
            name = "Visa",
            initialBalance = Money.fromMajorUnit(1_000_000L), // +1M surplus
            iconKey = "card",
            colorKey = "primary",
            nature = AccountNature.LIABILITY,
            type = WalletType.CREDIT_CARD,
        )

        val state = AssetsPortfolioAggregator.buildAssetsState(
            wallets = listOf(cashWallet, overpaidCard),
            walletStats = emptyList(),
            nonTransferTxs = emptyList(),
            debtSummary = emptyDebtSummary(),
            allocationMode = AllocationMode.ASSET,
            adjustWallet = null,
            ratesSnapshot = null,
        )

        assertThat(state.totalLiabilitiesVnd).isEqualTo(Money.ZERO)
        assertThat(state.totalAssetsVnd).isEqualTo(Money.fromMajorUnit(6_000_000L))
        assertThat(state.totalNetWorth).isEqualTo(Money.fromMajorUnit(6_000_000L))
        assertThat(state.liabilityWallets.first { it.wallet.id == 2L }.groupPercentage).isEqualTo(0f)
    }

    @Test
    fun `buildAssetsState subtracts overdrawn asset wallet from totalNetWorth`() {
        val cashWallet = Wallet(
            id = 1L,
            name = "Cash",
            initialBalance = Money.fromMajorUnit(5_000_000L),
            iconKey = "cash",
            colorKey = "primary",
            nature = AccountNature.ASSET,
            type = WalletType.CASH,
        )
        val overdrawnBank = Wallet(
            id = 2L,
            name = "Overdraft Bank",
            initialBalance = Money(-2_000_000_00L),
            iconKey = "bank",
            colorKey = "primary",
            nature = AccountNature.ASSET,
            type = WalletType.BANK,
        )

        val state = AssetsPortfolioAggregator.buildAssetsState(
            wallets = listOf(cashWallet, overdrawnBank),
            walletStats = emptyList(),
            nonTransferTxs = emptyList(),
            debtSummary = emptyDebtSummary(),
            allocationMode = AllocationMode.ASSET,
            adjustWallet = null,
            ratesSnapshot = null,
        )

        assertThat(state.totalAssetsVnd).isEqualTo(Money.fromMajorUnit(5_000_000L))
        assertThat(state.totalLiabilitiesVnd).isEqualTo(Money.ZERO)
        assertThat(state.totalNetWorth).isEqualTo(Money.fromMajorUnit(3_000_000L))
        assertThat(state.assetWallets.first { it.wallet.id == 1L }.groupPercentage).isWithin(0.001f).of(1f)
        assertThat(state.assetWallets.first { it.wallet.id == 2L }.groupPercentage).isEqualTo(0f)
    }

    @Test
    fun `buildAssetsState converts multi-currency transactions for netWorthChangePercentage`() {
        val vndWallet = Wallet(
            id = 1L,
            name = "VND Cash",
            initialBalance = Money.fromMajorUnit(5_000_000L),
            iconKey = "cash",
            colorKey = "primary",
            currencyCode = "VND",
        )
        val usdWallet = Wallet(
            id = 2L,
            name = "USD Bank",
            initialBalance = Money(10_000L), // $100.00 initial = 2.5M VND @ 25,000
            iconKey = "bank",
            colorKey = "primary",
            currencyCode = "USD",
        )
        val stats = listOf(
            WalletStats(
                walletId = 2L,
                allTimeIncome = Money(10_000L), // +$100.00 = +2.5M VND
                allTimeExpense = Money.ZERO,
                currentMonthIncome = Money(10_000L),
                currentMonthExpense = Money.ZERO,
                txCount = 1,
            ),
        )
        val txs = listOf(
            Transaction(
                id = 1L,
                amount = Money(10_000L), // +$100.00 in USD wallet
                type = TransactionType.INCOME,
                category = Category.SALARY,
                note = "USD Bonus",
                walletId = 2L,
                occurredAt = Instant.fromEpochMilliseconds(1_000L),
            ),
        )
        val rates = CurrencyRateSnapshot(
            baseCode = "VND",
            rates = mapOf("VND" to BigDecimal.ONE, "USD" to BigDecimal("0.00004")),
            lastUpdatedUtc = "2026-12-03",
            nextUpdateEpochSeconds = 0L,
        )

        val state = AssetsPortfolioAggregator.buildAssetsState(
            wallets = listOf(vndWallet, usdWallet),
            walletStats = stats,
            nonTransferTxs = txs,
            debtSummary = emptyDebtSummary(),
            allocationMode = AllocationMode.ASSET,
            adjustWallet = null,
            ratesSnapshot = rates,
        )

        // Total net worth = 5M (VND) + 5M ($200) = 10M; netFlow = +2.5M; startBalance = 7.5M -> +33.33%
        assertThat(state.totalNetWorth).isEqualTo(Money.fromMajorUnit(10_000_000L))
        assertThat(state.netWorthChangePercentage).isWithin(0.05f).of(33.333f)
    }

    private fun emptyDebtSummary(): DebtSummary = DebtSummary(
        totalToCollect = Money.ZERO,
        totalToPay = Money.ZERO,
        netBalance = Money.ZERO,
        activeDebtsCount = 0,
        overdueCount = 0,
        dueTodayCount = 0,
    )
}
