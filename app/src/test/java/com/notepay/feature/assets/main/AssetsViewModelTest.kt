package com.notepay.feature.assets.main

import android.content.Context
import androidx.lifecycle.viewModelScope
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import com.notepay.MainDispatcherRule
import com.notepay.R
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.data.remote.CurrencyRateRepository
import com.notepay.data.remote.CurrencyRateSnapshot
import com.notepay.domain.model.AccountNature
import com.notepay.domain.model.SyncSummary
import com.notepay.domain.model.Wallet
import com.notepay.domain.model.WalletPurpose
import com.notepay.domain.model.WalletType
import com.notepay.domain.money.Money
import com.notepay.domain.repository.SharedWalletRepository
import com.notepay.domain.repository.TransactionRepository
import com.notepay.domain.repository.WalletRepository
import com.notepay.domain.usecase.TransferBetweenWalletsUseCase
import com.notepay.domain.usecase.debt.DebtSummary
import com.notepay.domain.usecase.debt.GetDebtSummaryUseCase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import java.math.BigDecimal

@OptIn(ExperimentalCoroutinesApi::class)
class AssetsViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val walletRepository: WalletRepository = mockk(relaxed = true)
    private val transactionRepository: TransactionRepository = mockk(relaxed = true)
    private val getDebtSummaryUseCase: GetDebtSummaryUseCase = mockk(relaxed = true)
    private val transferBetweenWalletsUseCase: TransferBetweenWalletsUseCase = mockk(relaxed = true)
    private val currencyRateRepository: CurrencyRateRepository = mockk(relaxed = true)
    private val context: Context = mockk(relaxed = true)

    @Test
    fun `default wallet commit requests one widget refresh and launcher failure does not invalidate selection`() = runTest {
        every { context.getString(R.string.feedback_wallet_set_active) } returns "selected"
        every { context.getString(R.string.feedback_wallet_switch_failed) } returns "selection failed"
        val calls = mutableListOf<String>()
        coEvery { walletRepository.setActive(1L) } coAnswers {
            calls.add("wallet committed")
            Unit
        }
        coEvery { walletRepository.setActive(2L) } throws IllegalStateException("database unavailable")
        val viewModel = AssetsViewModel(
            context = context,
            walletRepository = walletRepository,
            transactionRepository = transactionRepository,
            getDebtSummaryUseCase = getDebtSummaryUseCase,
            transferBetweenWalletsUseCase = transferBetweenWalletsUseCase,
            currencyRateRepository = currencyRateRepository,
            onDefaultWalletChanged = {
                assertThat(it).isSameInstanceAs(context)
                calls.add("widget refresh")
                throw IllegalStateException("launcher unavailable")
            },
        )

        viewModel.feedback.test {
            viewModel.setActiveWallet(1L)
            assertThat(awaitItem().type).isEqualTo(FeedbackType.Success)
            viewModel.setActiveWallet(2L)
            assertThat(awaitItem().type).isEqualTo(FeedbackType.Error)
        }
        assertThat(calls).containsExactly("wallet committed", "widget refresh").inOrder()
        coVerify(exactly = 1) { walletRepository.setActive(1L) }
        coVerify(exactly = 1) { walletRepository.setActive(2L) }
    }

    @Test
    fun `net worth calculates total assets minus liabilities and debt summary`() = runTest {
        val cashWallet = Wallet(
            id = 1L,
            name = "Tiền mặt",
            initialBalance = Money(10_000_000_00L), // 10,000,000 VND
            iconKey = "cash",
            colorKey = "primary",
            nature = AccountNature.ASSET,
            type = WalletType.CASH,
            currencyCode = "VND",
        )
        val creditCard = Wallet(
            id = 2L,
            name = "Thẻ tín dụng",
            initialBalance = Money(-3_000_000_00L), // Dư nợ 3,000,000 VND
            iconKey = "card",
            colorKey = "primary",
            nature = AccountNature.LIABILITY,
            type = WalletType.CREDIT_CARD,
            currencyCode = "VND",
        )
        val debtSummary = DebtSummary(
            totalToCollect = Money.ZERO,
            totalToPay = Money(1_000_000_00L), // Nợ cá nhân 1,000,000 VND
            netBalance = Money(-1_000_000_00L),
            activeDebtsCount = 1,
            overdueCount = 0,
            dueTodayCount = 0,
        )

        coEvery { walletRepository.observeAll() } returns flowOf(listOf(cashWallet, creditCard))
        coEvery { transactionRepository.observeWalletStats(any(), any()) } returns flowOf(emptyList())
        coEvery { transactionRepository.observeRecentNonTransfers(any()) } returns flowOf(emptyList())
        coEvery { getDebtSummaryUseCase() } returns flowOf(debtSummary)
        coEvery { currencyRateRepository.getVndRates() } returns CurrencyRateSnapshot("VND", emptyMap(), "", 0L)

        val viewModel = AssetsViewModel(
            context = context,
            walletRepository = walletRepository,
            transactionRepository = transactionRepository,
            getDebtSummaryUseCase = getDebtSummaryUseCase,
            transferBetweenWalletsUseCase = transferBetweenWalletsUseCase,
            currencyRateRepository = currencyRateRepository,
        )

        viewModel.state.test {
            var current = awaitItem()
            while (current.isLoading) {
                current = awaitItem()
            }

            assertThat(current.totalAssetsVnd).isEqualTo(Money(10_000_000_00L))
            assertThat(current.totalLiabilitiesVnd).isEqualTo(Money(4_000_000_00L))
            assertThat(current.totalNetWorth).isEqualTo(Money(6_000_000_00L))
            assertThat(current.assetWallets).hasSize(1)
            assertThat(current.liabilityWallets).hasSize(1)
        }
    }

    @Test
    fun `multi-currency wallet balance is converted to VND in Net Worth`() = runTest {
        val usdWallet = Wallet(
            id = 10L,
            name = "Ví USD",
            initialBalance = Money(200_00L), // $200.00
            iconKey = "cash",
            colorKey = "primary",
            nature = AccountNature.ASSET,
            type = WalletType.CASH,
            currencyCode = "USD",
        )
        val rates = mapOf("USD" to BigDecimal("0.00004"))
        val snapshot = CurrencyRateSnapshot("VND", rates, "2026-11-19T00:00:00Z", 0L)

        coEvery { walletRepository.observeAll() } returns flowOf(listOf(usdWallet))
        coEvery { transactionRepository.observeWalletStats(any(), any()) } returns flowOf(emptyList())
        coEvery { transactionRepository.observeRecentNonTransfers(any()) } returns flowOf(emptyList())
        coEvery { getDebtSummaryUseCase() } returns flowOf(DebtSummary(Money.ZERO, Money.ZERO, Money.ZERO, 0, 0, 0))
        coEvery { currencyRateRepository.getVndRates() } returns snapshot

        val viewModel = AssetsViewModel(
            context = context,
            walletRepository = walletRepository,
            transactionRepository = transactionRepository,
            getDebtSummaryUseCase = getDebtSummaryUseCase,
            transferBetweenWalletsUseCase = transferBetweenWalletsUseCase,
            currencyRateRepository = currencyRateRepository,
        )

        viewModel.state.test {
            var current = awaitItem()
            while (current.isLoading) {
                current = awaitItem()
            }

            assertThat(current.hasForeignCurrency).isTrue()
            assertThat(current.rates).isEqualTo(rates)
            assertThat(current.totalAssetsVnd).isEqualTo(Money(5_000_000_00L))
            assertThat(current.totalNetWorth).isEqualTo(Money(5_000_000_00L))
        }
    }

    private fun adjustmentItem() = WalletAssetItem(
        wallet = com.notepay.domain.TestData.wallet(id = 55L).copy(type = WalletType.FUND, currencyCode = "VND"),
        balance = Money(100L), monthlyIncome = Money.ZERO, monthlyExpense = Money.ZERO, transactionCount = 0,
    )

    @Test
    fun `submitAdjustBalance delegates exact target to repository without direct wallet or transaction writes`() = runTest {
        coEvery { currencyRateRepository.getVndRates() } returns CurrencyRateSnapshot("VND", emptyMap(), "", 0L)
        coEvery { walletRepository.adjustPersonalBalance(55L, "VND", Money(12_000_000_00L)) } returns Unit
        every { context.getString(R.string.wallet_adjust_success) } returns "Balance adjusted"

        val viewModel = AssetsViewModel(
            context = context,
            walletRepository = walletRepository,
            transactionRepository = transactionRepository,
            getDebtSummaryUseCase = getDebtSummaryUseCase,
            transferBetweenWalletsUseCase = transferBetweenWalletsUseCase,
            currencyRateRepository = currencyRateRepository,
        )

        viewModel.feedback.test {
            viewModel.submitAdjustBalance(viewModel.openAdjustBalance(adjustmentItem()), 12_000_000_00L)
            val feedback = awaitItem()
            assertThat(feedback.type).isEqualTo(FeedbackType.Success)
            assertThat(feedback.message).isEqualTo("Balance adjusted")
            expectNoEvents()
        }
        coVerify(exactly = 1) { walletRepository.adjustPersonalBalance(55L, "VND", Money(12_000_000_00L)) }
        coVerify(exactly = 1) { walletRepository.adjustPersonalBalance(any(), any(), any()) }
        coVerify(exactly = 0) { walletRepository.upsert(any()) }
        coVerify(exactly = 0) {
            transactionRepository.upsert(any())
            transactionRepository.upsertPendingAutoCapture(any())
            transactionRepository.upsertTransferPair(any(), any())
            transactionRepository.linkAsInternalTransferPair(any(), any())
            transactionRepository.delete(any())
        }
    }

    @Test
    fun `submitAdjustBalance reports overflow as error without a fallback write`() = runTest {
        coEvery { currencyRateRepository.getVndRates() } returns CurrencyRateSnapshot("VND", emptyMap(), "", 0L)
        coEvery { walletRepository.adjustPersonalBalance(55L, "VND", Money(Long.MAX_VALUE)) } throws
            ArithmeticException("out of range")
        every { context.getString(R.string.wallet_update_failed) } returns "Balance update failed"

        val viewModel = AssetsViewModel(
            context = context,
            walletRepository = walletRepository,
            transactionRepository = transactionRepository,
            getDebtSummaryUseCase = getDebtSummaryUseCase,
            transferBetweenWalletsUseCase = transferBetweenWalletsUseCase,
            currencyRateRepository = currencyRateRepository,
        )

        viewModel.feedback.test {
            viewModel.submitAdjustBalance(viewModel.openAdjustBalance(adjustmentItem()), Long.MAX_VALUE)
            val feedback = awaitItem()
            assertThat(feedback.type).isEqualTo(FeedbackType.Error)
            assertThat(feedback.message).isEqualTo("Balance update failed")
            expectNoEvents()
        }
        coVerify(exactly = 1) { walletRepository.adjustPersonalBalance(55L, "VND", Money(Long.MAX_VALUE)) }
        coVerify(exactly = 0) { walletRepository.upsert(any()) }
        coVerify(exactly = 0) {
            transactionRepository.upsert(any())
            transactionRepository.upsertPendingAutoCapture(any())
            transactionRepository.upsertTransferPair(any(), any())
            transactionRepository.linkAsInternalTransferPair(any(), any())
            transactionRepository.delete(any())
        }
    }

    @Test
    fun `adjustment ignores concurrent and dismissed sheet callbacks but explicit retry remains available`() = runTest {
        coEvery { currencyRateRepository.getVndRates() } returns CurrencyRateSnapshot("VND", emptyMap(), "", 0L)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { walletRepository.adjustPersonalBalance(55L, "VND", Money(150L)) } coAnswers {
            entered.complete(Unit)
            release.await()
        }
        every { context.getString(R.string.wallet_adjust_success) } returns "Balance adjusted"
        every { context.getString(R.string.wallet_update_failed) } returns "Balance update failed"
        val viewModel = AssetsViewModel(
            context = context, walletRepository = walletRepository, transactionRepository = transactionRepository,
            getDebtSummaryUseCase = getDebtSummaryUseCase, transferBetweenWalletsUseCase = transferBetweenWalletsUseCase,
            currencyRateRepository = currencyRateRepository,
        )
        val item = adjustmentItem()
        val firstSheet = viewModel.openAdjustBalance(item)
        viewModel.feedback.test {
            viewModel.submitAdjustBalance(firstSheet, 150L)
            entered.await()
            viewModel.submitAdjustBalance(firstSheet, 150L)
            viewModel.closeAdjustBalance(firstSheet)
            val reopened = viewModel.openAdjustBalance(item)
            assertThat(reopened.requestId).isNotEqualTo(firstSheet.requestId)
            viewModel.closeAdjustBalance(firstSheet)
            viewModel.submitAdjustBalance(firstSheet, 151L)
            viewModel.submitAdjustBalance(reopened, 152L)
            release.complete(Unit)
            assertThat(awaitItem().type).isEqualTo(FeedbackType.Success)
            advanceUntilIdle()
            viewModel.closeAdjustBalance(firstSheet)
            viewModel.submitAdjustBalance(firstSheet, 153L)
            coEvery { walletRepository.adjustPersonalBalance(55L, "VND", Money(160L)) } throws ArithmeticException("retry")
            viewModel.submitAdjustBalance(reopened, 160L)
            assertThat(awaitItem().type).isEqualTo(FeedbackType.Error)
            advanceUntilIdle()
            coEvery { walletRepository.adjustPersonalBalance(55L, "VND", Money(160L)) } returns Unit
            viewModel.submitAdjustBalance(reopened, 160L)
            assertThat(awaitItem().type).isEqualTo(FeedbackType.Success)
            advanceUntilIdle()
            viewModel.submitAdjustBalance(reopened, 161L)
            coVerify(exactly = 3) { walletRepository.adjustPersonalBalance(any(), any(), any()) }
            expectNoEvents()
        }
        coVerify(exactly = 1) { walletRepository.adjustPersonalBalance(55L, "VND", Money(150L)) }
        coVerify(exactly = 2) { walletRepository.adjustPersonalBalance(55L, "VND", Money(160L)) }
        coVerify(exactly = 0) { walletRepository.upsert(any()) }
    }

    @Test
    fun `displayed adjustment sheet survives independent portfolio refresh`() = runTest {
        val item = adjustmentItem()
        val wallets = MutableStateFlow(listOf(item.wallet))
        var nextQueryRows: List<Wallet>? = null
        var walletObservations = 0
        coEvery { walletRepository.observeAll() } answers {
            walletObservations++
            nextQueryRows?.let { flowOf(it) } ?: wallets
        }
        coEvery { transactionRepository.observeWalletStats(any(), any()) } returns flowOf(emptyList())
        coEvery { transactionRepository.observeRecentNonTransfers(any()) } returns flowOf(emptyList())
        coEvery { getDebtSummaryUseCase() } returns flowOf(DebtSummary(Money.ZERO, Money.ZERO, Money.ZERO, 0, 0, 0))
        coEvery { currencyRateRepository.getVndRates() } returns CurrencyRateSnapshot("VND", emptyMap(), "", 0L)
        val viewModel = AssetsViewModel(
            context = context, walletRepository = walletRepository, transactionRepository = transactionRepository,
            getDebtSummaryUseCase = getDebtSummaryUseCase, transferBetweenWalletsUseCase = transferBetweenWalletsUseCase,
            currencyRateRepository = currencyRateRepository,
        )
        val observed = mutableListOf<AssetsUiState>()
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.state.collect { observed += it }
        }
        try {
            // The real portfolio period flow schedules the next real midnight.
            // Drain immediate work only; advancing virtual time cannot move Clock.System.
            runCurrent()
            assertThat(viewModel.state.value.isLoading).isFalse()
            assertThat(viewModel.state.value.wallets.single().wallet.id).isEqualTo(item.wallet.id)
            val observations = walletObservations
            val target = viewModel.openAdjustBalance(item)
            runCurrent()
            assertThat(viewModel.state.value.adjustBalanceWallet).isSameInstanceAs(target)
            assertThat(walletObservations).isEqualTo(observations)
            val openedAt = observed.size
            wallets.value = listOf(item.wallet.copy(initialBalance = Money(999L)))
            runCurrent()
            assertThat(viewModel.state.value.wallets.single().balance).isEqualTo(Money(999L))
            assertThat(viewModel.state.value.adjustBalanceWallet).isSameInstanceAs(target)

            // Require fresh data that only the next actual repository query can supply.
            nextQueryRows = listOf(item.wallet.copy(initialBalance = Money(1001L)))
            viewModel.retryLoading()
            runCurrent()
            assertThat(walletObservations).isGreaterThan(observations)
            assertThat(viewModel.state.value.wallets.single().balance).isEqualTo(Money(1001L))
            assertThat(viewModel.state.value.isLoading).isFalse()
            assertThat(viewModel.state.value.adjustBalanceWallet).isSameInstanceAs(target)
            assertThat(viewModel.state.value.isAdjustBalanceSubmitting).isFalse()
            val refreshStates = observed.drop(openedAt)
            assertThat(refreshStates).isNotEmpty()
            assertThat(refreshStates.all { it.adjustBalanceWallet === target }).isTrue()
        } finally {
            collector.cancelAndJoin()
            viewModel.viewModelScope.cancel()
        }
    }

    @Test
    fun `totalNetWorth and totalAssetsVnd exclude wallets with includeInTotalBalance false`() = runTest {
        val personalWallet = Wallet(
            id = 1L,
            name = "Ví cá nhân",
            initialBalance = Money.fromMajorUnit(10_000_000L),
            iconKey = "cash",
            colorKey = "primary",
            purpose = WalletPurpose.PERSONAL,
            includeInTotalBalance = true,
        )
        val businessWallet = Wallet(
            id = 2L,
            name = "Ví kinh doanh shop",
            initialBalance = Money.fromMajorUnit(50_000_000L),
            iconKey = "business",
            colorKey = "secondary",
            purpose = WalletPurpose.BUSINESS,
            includeInTotalBalance = false,
        )

        coEvery { walletRepository.observeAll() } returns flowOf(listOf(personalWallet, businessWallet))
        coEvery { transactionRepository.observeWalletStats(any(), any()) } returns flowOf(emptyList())
        coEvery { transactionRepository.observeRecentNonTransfers(any()) } returns flowOf(emptyList())
        coEvery { getDebtSummaryUseCase() } returns flowOf(DebtSummary(Money.ZERO, Money.ZERO, Money.ZERO, 0, 0, 0))
        coEvery { currencyRateRepository.getVndRates() } returns CurrencyRateSnapshot("VND", emptyMap(), "", 0L)

        val viewModel = AssetsViewModel(
            context = context,
            walletRepository = walletRepository,
            transactionRepository = transactionRepository,
            getDebtSummaryUseCase = getDebtSummaryUseCase,
            transferBetweenWalletsUseCase = transferBetweenWalletsUseCase,
            currencyRateRepository = currencyRateRepository,
        )

        viewModel.state.test {
            var current = awaitItem()
            while (current.isLoading) {
                current = awaitItem()
            }

            // Business wallet (50M) has includeInTotalBalance = false -> personal total remains 10M
            assertThat(current.totalAssetsVnd).isEqualTo(Money.fromMajorUnit(10_000_000L))
            assertThat(current.totalNetWorth).isEqualTo(Money.fromMajorUnit(10_000_000L))
            assertThat(current.excludedWalletCount).isEqualTo(1)
            assertThat(current.assetWallets).hasSize(2)
            assertThat(current.wallets).hasSize(2)
        }
    }

    @Test
    fun `pendingSyncCount reflects outbox flow and syncPendingOutbox syncs shared wallets`() = runTest {
        val wallet = Wallet(
            id = 1L,
            name = "Ví chung",
            initialBalance = Money.fromMajorUnit(1_000_000L),
            iconKey = "cash",
            colorKey = "primary",
            isShared = true,
        )
        val sharedWalletRepository = mockk<SharedWalletRepository>(relaxed = true) {
            every { isCloudConfigured } returns true
            every { observePendingSyncCount() } returns flowOf(3)
            coEvery { syncAllSharedWallets() } returns Result.success(
                SyncSummary(pushedCount = 2, pulledWalletsCount = 1, pulledTransactionsCount = 1),
            )
        }
        every { context.resources } returns mockk(relaxed = true) {
            every { getQuantityString(R.plurals.shared_wallet_sync_success, 1, 2, 1) } returns "Synced 2, pulled 1"
        }
        coEvery { walletRepository.observeAll() } returns flowOf(listOf(wallet))
        coEvery { transactionRepository.observeWalletStats(any(), any()) } returns flowOf(emptyList())
        coEvery { transactionRepository.observeRecentNonTransfers(any()) } returns flowOf(emptyList())
        coEvery { getDebtSummaryUseCase() } returns flowOf(DebtSummary(Money.ZERO, Money.ZERO, Money.ZERO, 0, 0, 0))
        coEvery { currencyRateRepository.getVndRates() } returns CurrencyRateSnapshot("VND", emptyMap(), "", 0L)

        val viewModel = AssetsViewModel(
            context = context,
            walletRepository = walletRepository,
            transactionRepository = transactionRepository,
            getDebtSummaryUseCase = getDebtSummaryUseCase,
            transferBetweenWalletsUseCase = transferBetweenWalletsUseCase,
            currencyRateRepository = currencyRateRepository,
            sharedWalletRepository = sharedWalletRepository,
        )

        viewModel.state.test {
            var current = awaitItem()
            while (current.isLoading) {
                current = awaitItem()
            }
            assertThat(current.pendingSyncCount).isEqualTo(3)
            cancelAndIgnoreRemainingEvents()
        }

        viewModel.feedback.test {
            viewModel.syncPendingOutbox()
            advanceUntilIdle()
            val feedback = awaitItem()
            assertThat(feedback.type).isEqualTo(FeedbackType.Success)
            assertThat(feedback.message).isEqualTo("Synced 2, pulled 1")
        }
        coVerify(exactly = 1) { sharedWalletRepository.syncAllSharedWallets() }
    }
}
