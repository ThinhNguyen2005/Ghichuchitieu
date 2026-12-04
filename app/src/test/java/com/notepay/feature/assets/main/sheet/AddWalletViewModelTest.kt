package com.notepay.feature.assets.main.sheet

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import com.google.common.truth.Truth.assertThat
import com.notepay.MainDispatcherRule
import com.notepay.R
import com.notepay.data.remote.VietQrBankRepository
import com.notepay.domain.model.AccountNature
import com.notepay.domain.model.Wallet
import com.notepay.domain.model.WalletPurpose
import com.notepay.domain.model.WalletStats
import com.notepay.domain.model.WalletType
import com.notepay.domain.money.Money
import com.notepay.domain.repository.TransactionRepository
import com.notepay.domain.repository.WalletRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AddWalletViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val walletRepository: WalletRepository = mockk(relaxed = true)
    private val transactionRepository: TransactionRepository = mockk(relaxed = true)
    private val vietQrBankRepository: VietQrBankRepository = mockk(relaxed = true)
    private val context: Context = mockk(relaxed = true)

    @Test
    fun `switching account nature updates wallet type and default icon`() = runTest {
        coEvery { walletRepository.observeAll() } returns flowOf(emptyList())
        coEvery { vietQrBankRepository.getBanks() } returns emptyList()

        val viewModel = AddWalletViewModel(
            walletRepository = walletRepository,
            transactionRepository = transactionRepository,
            savedStateHandle = SavedStateHandle(),
            vietQrBankRepository = vietQrBankRepository,
            context = context,
        )
        advanceUntilIdle()

        assertThat(viewModel.state.value.accountNature).isEqualTo(AccountNature.ASSET)
        assertThat(viewModel.state.value.walletType).isEqualTo(WalletType.CASH)

        viewModel.onNatureChanged(AccountNature.LIABILITY)

        assertThat(viewModel.state.value.accountNature).isEqualTo(AccountNature.LIABILITY)
        assertThat(viewModel.state.value.walletType).isEqualTo(WalletType.CREDIT_CARD)
        assertThat(viewModel.state.value.iconKey).isEqualTo("card")
    }

    @Test
    fun `currency selection updates in create mode`() = runTest {
        coEvery { walletRepository.observeAll() } returns flowOf(emptyList())
        coEvery { vietQrBankRepository.getBanks() } returns emptyList()

        val viewModel = AddWalletViewModel(
            walletRepository = walletRepository,
            transactionRepository = transactionRepository,
            savedStateHandle = SavedStateHandle(),
            vietQrBankRepository = vietQrBankRepository,
            context = context,
        )
        advanceUntilIdle()

        viewModel.onCurrencyChanged("USD")
        assertThat(viewModel.state.value.currencyCode).isEqualTo("USD")
    }

    @Test
    fun `currency is locked when wallet has transactions`() = runTest {
        val existingWallet = Wallet(
            id = 42L,
            name = "Thẻ Techcombank",
            initialBalance = Money(1_000_000_00L),
            iconKey = "card",
            colorKey = "primary",
            type = WalletType.BANK,
            currencyCode = "VND",
        )
        val stats = WalletStats(
            walletId = 42L,
            currentMonthIncome = Money.ZERO,
            currentMonthExpense = Money.ZERO,
            allTimeIncome = Money.ZERO,
            allTimeExpense = Money.ZERO,
            txCount = 15,
        )

        coEvery { walletRepository.observeAll() } returns flowOf(listOf(existingWallet))
        coEvery { walletRepository.getById(42L) } returns existingWallet
        coEvery { transactionRepository.observeWalletStats(any(), any()) } returns flowOf(listOf(stats))
        coEvery { vietQrBankRepository.getBanks() } returns emptyList()

        val viewModel = AddWalletViewModel(
            walletRepository = walletRepository,
            transactionRepository = transactionRepository,
            savedStateHandle = SavedStateHandle(mapOf("id" to 42L)),
            vietQrBankRepository = vietQrBankRepository,
            context = context,
        )
        advanceUntilIdle()

        val state = viewModel.state.value
        assertThat(state.isEditMode).isTrue()
        assertThat(state.transactionCount).isEqualTo(15)
        assertThat(state.isCurrencyLocked).isTrue()
        assertThat(state.canDeleteDirectly).isFalse()
        assertThat(state.canArchive).isTrue()

        viewModel.onCurrencyChanged("USD")
        assertThat(viewModel.state.value.currencyCode).isEqualTo("VND")
    }

    @Test
    fun `wallet with zero transactions allows direct delete`() = runTest {
        val emptyWallet = Wallet(
            id = 100L,
            name = "Ví mới tạo",
            initialBalance = Money.ZERO,
            iconKey = "cash",
            colorKey = "primary",
            type = WalletType.CASH,
            currencyCode = "VND",
        )
        val stats = WalletStats(
            walletId = 100L,
            currentMonthIncome = Money.ZERO,
            currentMonthExpense = Money.ZERO,
            allTimeIncome = Money.ZERO,
            allTimeExpense = Money.ZERO,
            txCount = 0,
        )

        coEvery { walletRepository.observeAll() } returns flowOf(listOf(emptyWallet))
        coEvery { walletRepository.getById(100L) } returns emptyWallet
        coEvery { transactionRepository.observeWalletStats(any(), any()) } returns flowOf(listOf(stats))
        coEvery { vietQrBankRepository.getBanks() } returns emptyList()

        val viewModel = AddWalletViewModel(
            walletRepository = walletRepository,
            transactionRepository = transactionRepository,
            savedStateHandle = SavedStateHandle(mapOf("id" to 100L)),
            vietQrBankRepository = vietQrBankRepository,
            context = context,
        )
        advanceUntilIdle()

        val state = viewModel.state.value
        assertThat(state.isEditMode).isTrue()
        assertThat(state.transactionCount).isEqualTo(0)
        assertThat(state.canDeleteDirectly).isTrue()
        assertThat(state.canArchive).isFalse()
    }

    @Test
    fun `saving a credit card stores credit limit and liability nature`() = runTest {
        coEvery { walletRepository.observeAll() } returns flowOf(emptyList())
        coEvery { vietQrBankRepository.getBanks() } returns emptyList()
        coEvery { walletRepository.upsert(any()) } returns 1L
        every { context.getString(R.string.wallet_created) } returns "Wallet created"

        val viewModel = AddWalletViewModel(
            walletRepository = walletRepository,
            transactionRepository = transactionRepository,
            savedStateHandle = SavedStateHandle(),
            vietQrBankRepository = vietQrBankRepository,
            context = context,
        )
        advanceUntilIdle()

        viewModel.onNameChanged("Thẻ VPBank StepUp")
        viewModel.onNatureChanged(AccountNature.LIABILITY)
        viewModel.onWalletTypeChanged(WalletType.CREDIT_CARD)
        viewModel.onCreditLimitChanged("50000000") // 50,000,000 VND
        viewModel.save()
        advanceUntilIdle()

        coVerify {
            walletRepository.upsert(
                match { wallet ->
                    wallet.name == "Thẻ VPBank StepUp" &&
                        wallet.nature == AccountNature.LIABILITY &&
                        wallet.type == WalletType.CREDIT_CARD &&
                        wallet.creditLimit == Money(50_000_000_00L)
                }
            )
        }
    }

    @Test
    fun `saving a savings goal wallet persists purpose target amount target date and exclusion toggle`() = runTest {
        coEvery { walletRepository.observeAll() } returns flowOf(emptyList())
        coEvery { vietQrBankRepository.getBanks() } returns emptyList()
        coEvery { walletRepository.upsert(any()) } returns 2L
        every { context.getString(R.string.wallet_created) } returns "Wallet created"

        val viewModel = AddWalletViewModel(
            walletRepository = walletRepository,
            transactionRepository = transactionRepository,
            savedStateHandle = SavedStateHandle(),
            vietQrBankRepository = vietQrBankRepository,
            context = context,
        )
        advanceUntilIdle()

        viewModel.onNameChanged("Quỹ cưới 2027")
        viewModel.onPurposeChanged(WalletPurpose.SAVINGS_GOAL)
        viewModel.onTargetAmountChanged("100000000")
        viewModel.onTargetDateChanged(21_000L)
        viewModel.onIncludeInTotalBalanceChanged(false)
        viewModel.save()
        advanceUntilIdle()

        coVerify {
            walletRepository.upsert(
                match { wallet ->
                    wallet.name == "Quỹ cưới 2027" &&
                        wallet.purpose == WalletPurpose.SAVINGS_GOAL &&
                        wallet.targetAmount == Money.fromMajorUnit(100_000_000L) &&
                        wallet.targetDateEpochDay == 21_000L &&
                        !wallet.includeInTotalBalance
                },
            )
        }
    }

    @Test
    fun `creating and editing USD wallet preserves decimal cents and resanitizes when switching to VND`() = runTest {
        coEvery { walletRepository.observeAll() } returns flowOf(emptyList())
        coEvery { vietQrBankRepository.getBanks() } returns emptyList()
        coEvery { walletRepository.upsert(any()) } returns 5L
        every { context.getString(R.string.wallet_created) } returns "Wallet created"

        val createVm = AddWalletViewModel(
            walletRepository = walletRepository,
            transactionRepository = transactionRepository,
            savedStateHandle = SavedStateHandle(),
            vietQrBankRepository = vietQrBankRepository,
            context = context,
        )
        advanceUntilIdle()

        createVm.onNameChanged("USD Travel")
        createVm.onCurrencyChanged("USD")
        createVm.onInitialBalanceChanged("100.50")
        createVm.onHasBudgetLimitChanged(true)
        createVm.onBudgetPeriodChanged(BudgetPeriod.DAILY)
        createVm.onBudgetLimitChanged("50.25")
        createVm.onNatureChanged(AccountNature.LIABILITY)
        createVm.onWalletTypeChanged(WalletType.CREDIT_CARD)
        createVm.onCreditLimitChanged("1000.50")
        createVm.onPurposeChanged(WalletPurpose.SAVINGS_GOAL)
        createVm.onTargetAmountChanged("250.75")
        createVm.save()
        advanceUntilIdle()

        coVerify {
            walletRepository.upsert(
                match { wallet ->
                    wallet.currencyCode == "USD" &&
                        wallet.initialBalance == Money(10_050L) &&
                        wallet.budgetLimit == Money(5_025L * 30L) &&
                        wallet.creditLimit == Money(100_050L) &&
                        wallet.targetAmount == Money(25_075L)
                },
            )
        }

        createVm.onCurrencyChanged("VND")
        assertThat(createVm.state.value.initialBalanceInput).isEqualTo("100")

        val usdWallet = Wallet(
            id = 55L,
            name = "USD Cash",
            initialBalance = Money(10_050L),
            iconKey = "cash",
            colorKey = "primary",
            currencyCode = "USD",
            budgetLimit = Money(5_025L),
            targetAmount = Money(25_075L),
            purpose = WalletPurpose.SAVINGS_GOAL,
        )
        coEvery { walletRepository.getById(55L) } returns usdWallet
        coEvery { walletRepository.observeAll() } returns flowOf(listOf(usdWallet))
        coEvery { transactionRepository.observeWalletStats(any(), any()) } returns flowOf(emptyList())

        val editVm = AddWalletViewModel(
            walletRepository = walletRepository,
            transactionRepository = transactionRepository,
            savedStateHandle = SavedStateHandle(mapOf("id" to 55L)),
            vietQrBankRepository = vietQrBankRepository,
            context = context,
        )
        advanceUntilIdle()

        assertThat(editVm.state.value.initialBalanceInput).isEqualTo("100.50")
        assertThat(editVm.state.value.budgetLimitInput).isEqualTo("50.25")
        assertThat(editVm.state.value.targetAmountInput).isEqualTo("250.75")
    }
}
