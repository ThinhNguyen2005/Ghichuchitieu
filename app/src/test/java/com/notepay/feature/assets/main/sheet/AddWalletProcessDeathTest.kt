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
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AddWalletProcessDeathTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val walletRepository: WalletRepository = mockk(relaxed = true)
    private val transactionRepository: TransactionRepository = mockk(relaxed = true)
    private val vietQrBankRepository: VietQrBankRepository = mockk(relaxed = true)
    private val context: Context = mockk(relaxed = true)

    private fun createViewModel(savedStateHandle: SavedStateHandle): AddWalletViewModel =
        AddWalletViewModel(
            walletRepository = walletRepository,
            transactionRepository = transactionRepository,
            savedStateHandle = savedStateHandle,
            vietQrBankRepository = vietQrBankRepository,
            context = context,
        )

    @Test
    fun `create mode restores all draft fields across process death and clears on save`() = runTest {
        coEvery { walletRepository.observeAll() } returns flowOf(emptyList())
        coEvery { vietQrBankRepository.getBanks() } returns emptyList()
        coEvery { walletRepository.upsert(any()) } returns 10L
        every { context.getString(R.string.wallet_created) } returns "Wallet created"

        val handle = SavedStateHandle()
        val firstVm = createViewModel(handle)
        advanceUntilIdle()

        firstVm.onNameChanged("Quỹ du lịch Nhật")
        firstVm.onInitialBalanceChanged("15000000")
        firstVm.onHasBudgetLimitChanged(true)
        firstVm.onBudgetLimitChanged("3000000")
        firstVm.onBudgetPeriodChanged(BudgetPeriod.WEEKLY)
        firstVm.onIconChanged("bank")
        firstVm.onColorChanged("emerald")
        firstVm.onCurrencyChanged("JPY")
        firstVm.onPurposeChanged(WalletPurpose.SAVINGS_GOAL)
        firstVm.onTargetAmountChanged("80000000")
        firstVm.onTargetDateChanged(20_900L)
        firstVm.onIncludeInTotalBalanceChanged(false)
        firstVm.onLinkedBankChanged("com.vcb", "970436")
        firstVm.onAccountNumberChanged("0123456789")
        firstVm.onAccountNameChanged("NGUYEN VAN A")

        val restoredVm = createViewModel(handle)
        advanceUntilIdle()

        val state = restoredVm.state.value
        assertThat(state.isEditMode).isFalse()
        assertThat(state.name).isEqualTo("Quỹ du lịch Nhật")
        assertThat(state.initialBalanceInput).isEqualTo("15000000")
        assertThat(state.hasBudgetLimit).isTrue()
        assertThat(state.budgetLimitInput).isEqualTo("3000000")
        assertThat(state.budgetPeriod).isEqualTo(BudgetPeriod.WEEKLY)
        assertThat(state.iconKey).isEqualTo("bank")
        assertThat(state.colorKey).isEqualTo("emerald")
        assertThat(state.currencyCode).isEqualTo("JPY")
        assertThat(state.purpose).isEqualTo(WalletPurpose.SAVINGS_GOAL)
        assertThat(state.targetAmountInput).isEqualTo("80000000")
        assertThat(state.targetDateEpochDay).isEqualTo(20_900L)
        assertThat(state.includeInTotalBalance).isFalse()
        assertThat(state.linkedPackageName).isEqualTo("com.vcb")
        assertThat(state.bankBin).isEqualTo("970436")
        assertThat(state.accountNumber).isEqualTo("0123456789")
        assertThat(state.accountName).isEqualTo("NGUYEN VAN A")

        restoredVm.save()
        advanceUntilIdle()

        val freshVm = createViewModel(handle)
        advanceUntilIdle()
        assertThat(freshVm.state.value.name).isEmpty()
        assertThat(freshVm.state.value.initialBalanceInput).isEmpty()
    }

    @Test
    fun `edit mode preserves unsaved draft edits without DB reload clobbering`() = runTest {
        val existingWallet = Wallet(
            id = 42L,
            name = "Ví gốc",
            initialBalance = Money(1_000_000_00L),
            iconKey = "cash",
            colorKey = "primary",
            type = WalletType.CASH,
            nature = AccountNature.ASSET,
            currencyCode = "VND",
        )
        val stats = WalletStats(
            walletId = 42L,
            currentMonthIncome = Money.ZERO,
            currentMonthExpense = Money.ZERO,
            allTimeIncome = Money.ZERO,
            allTimeExpense = Money.ZERO,
            txCount = 3,
        )
        coEvery { walletRepository.observeAll() } returns flowOf(listOf(existingWallet))
        coEvery { walletRepository.getById(42L) } returns existingWallet
        coEvery { transactionRepository.observeWalletStats(any(), any()) } returns flowOf(listOf(stats))
        coEvery { vietQrBankRepository.getBanks() } returns emptyList()

        val handle = SavedStateHandle(mapOf("id" to 42L))
        val firstVm = createViewModel(handle)
        advanceUntilIdle()

        firstVm.onNameChanged("Ví đã sửa tên")
        firstVm.onColorChanged("cobalt")
        firstVm.onNatureChanged(AccountNature.LIABILITY)
        firstVm.onCreditLimitChanged("25000000")
        firstVm.onIncludeInTotalBalanceChanged(false)

        val restoredVm = createViewModel(handle)
        advanceUntilIdle()

        val state = restoredVm.state.value
        assertThat(state.isEditMode).isTrue()
        assertThat(state.transactionCount).isEqualTo(3)
        assertThat(state.name).isEqualTo("Ví đã sửa tên")
        assertThat(state.colorKey).isEqualTo("cobalt")
        assertThat(state.accountNature).isEqualTo(AccountNature.LIABILITY)
        assertThat(state.walletType).isEqualTo(WalletType.CREDIT_CARD)
        assertThat(state.creditLimitInput).isEqualTo("25000000")
        assertThat(state.includeInTotalBalance).isFalse()
    }
}
