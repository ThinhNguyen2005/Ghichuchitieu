package com.notepay.feature.assets.main

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import com.notepay.MainDispatcherRule
import com.notepay.R
import com.notepay.data.remote.CurrencyRateRepository
import com.notepay.data.remote.CurrencyRateSnapshot
import com.notepay.domain.model.Wallet
import com.notepay.domain.money.Money
import com.notepay.domain.repository.TransactionRepository
import com.notepay.domain.repository.WalletRepository
import com.notepay.domain.usecase.TransferBetweenWalletsUseCase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class QuickTransferProcessDeathTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val sourceWallet = Wallet(
        id = 10L,
        name = "Tiền mặt",
        initialBalance = Money.fromMajorUnit(1_000_000L),
        iconKey = "cash",
        colorKey = "primary",
    )

    private val targetWallet = Wallet(
        id = 20L,
        name = "Ngân hàng",
        initialBalance = Money.fromMajorUnit(2_000_000L),
        iconKey = "bank",
        colorKey = "primary",
    )

    @Test
    fun `recreating QuickTransferViewModel with SavedStateHandle restores in-progress transfer draft`() {
        val handle = SavedStateHandle()
        val firstVm = createViewModel(handle)
        firstVm.open(fromWalletId = 10L)
        firstVm.onToWalletChanged(20L)
        firstVm.onAmountChanged("250000")
        firstVm.onNoteChanged("Quỹ chung")

        val restoredVm = createViewModel(handle)
        val restored = restoredVm.form.value
        assertThat(restored.isVisible).isTrue()
        assertThat(restored.fromWalletId).isEqualTo(10L)
        assertThat(restored.toWalletId).isEqualTo(20L)
        assertThat(restored.amountInput).isEqualTo("250000")
        assertThat(restored.note).isEqualTo("Quỹ chung")
    }

    @Test
    fun `close persists hidden state so recreate keeps sheet closed`() {
        val handle = SavedStateHandle()
        val firstVm = createViewModel(handle)
        firstVm.open(fromWalletId = 10L)
        firstVm.onToWalletChanged(20L)
        firstVm.onAmountChanged("150000")
        firstVm.onNoteChanged("Đóng nháp")
        firstVm.close()

        val restoredVm = createViewModel(handle)
        val restored = restoredVm.form.value
        assertThat(restored.isVisible).isFalse()
    }

    @Test
    fun `open clears stale persisted draft before process death`() {
        val handle = SavedStateHandle()
        val firstVm = createViewModel(handle)
        firstVm.open(fromWalletId = 10L)
        firstVm.onToWalletChanged(20L)
        firstVm.onAmountChanged("250000")
        firstVm.onNoteChanged("Nháp cũ")
        firstVm.close()

        firstVm.open(fromWalletId = 20L)

        val restoredVm = createViewModel(handle)
        val restored = restoredVm.form.value
        assertThat(restored.isVisible).isTrue()
        assertThat(restored.fromWalletId).isEqualTo(20L)
        assertThat(restored.toWalletId).isNull()
        assertThat(restored.amountInput).isEmpty()
        assertThat(restored.note).isEmpty()
    }

    @Test
    fun `successful executeTransfer clears persisted draft so recreate keeps sheet closed`() = runTest {
        val handle = SavedStateHandle()
        val transferUseCase = mockk<TransferBetweenWalletsUseCase>()
        coEvery {
            transferUseCase.invoke(any(), any(), any(), any(), any(), any(), any(), any())
        } returns Result.success(Unit)
        val firstVm = createViewModel(
            savedStateHandle = handle,
            wallets = listOf(sourceWallet, targetWallet),
            transferBetweenWalletsUseCase = transferUseCase,
        )

        firstVm.wallets.test {
            var loaded = awaitItem()
            while (loaded.isEmpty()) {
                loaded = awaitItem()
            }
            firstVm.open(fromWalletId = 10L)
            firstVm.onToWalletChanged(20L)
            firstVm.onAmountChanged("250000")
            firstVm.onNoteChanged("Quỹ chung")
            firstVm.executeTransfer()
            runCurrent()
            cancelAndIgnoreRemainingEvents()
        }

        val restoredVm = createViewModel(handle, wallets = listOf(sourceWallet, targetWallet))
        val restored = restoredVm.form.value
        assertThat(restored.isVisible).isFalse()
        assertThat(restored.fromWalletId).isNull()
        assertThat(restored.toWalletId).isNull()
        assertThat(restored.amountInput).isEmpty()
        assertThat(restored.note).isEmpty()
    }

    @Test
    fun `in-flight submission is not restored as an editable draft`() = runTest {
        val handle = SavedStateHandle()
        val transferUseCase = mockk<TransferBetweenWalletsUseCase>()
        val outcome = CompletableDeferred<Result<Unit>>()
        coEvery { transferUseCase.invoke(any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers { outcome.await() }
        val firstVm = createViewModel(handle, listOf(sourceWallet, targetWallet), transferUseCase)

        firstVm.prepareTransferDraft()
        firstVm.executeTransfer()
        runCurrent()

        assertThat(firstVm.form.value.isSubmitting).isTrue()
        assertThat(createViewModel(handle).form.value).isEqualTo(TransferFormState())
        outcome.complete(Result.success(Unit))
    }

    @Test
    fun `known submission failure restores editable retry`() = runTest {
        val handle = SavedStateHandle()
        val transferUseCase = mockk<TransferBetweenWalletsUseCase>()
        coEvery { transferUseCase.invoke(any(), any(), any(), any(), any(), any(), any(), any()) } returnsMany listOf(
            Result.failure(IllegalStateException()),
            Result.success(Unit),
        )
        val firstVm = createViewModel(handle, listOf(sourceWallet, targetWallet), transferUseCase)

        firstVm.prepareTransferDraft()
        firstVm.executeTransfer()
        runCurrent()
        assertThat(firstVm.form.value.submitError).isEqualTo(TransferError.Failed)

        val restoredVm = createViewModel(handle, listOf(sourceWallet, targetWallet), transferUseCase)
        restoredVm.wallets.first { it.isNotEmpty() }
        val restored = restoredVm.form.value
        assertThat(restored.isVisible).isTrue()
        assertThat(restored.isSubmitting).isFalse()
        assertThat(restored.amountInput).isEqualTo("250000")
        assertThat(restored.note).isEqualTo("Quỹ chung")

        restoredVm.executeTransfer()
        runCurrent()
        coVerify(exactly = 2) { transferUseCase.invoke(any(), any(), any(), any(), any(), any(), any(), any()) }
        assertThat(restoredVm.form.value).isEqualTo(TransferFormState())
    }

    @Test
    fun `cancelled submission clears uncertain draft before restore`() = runTest {
        val handle = SavedStateHandle()
        val transferUseCase = mockk<TransferBetweenWalletsUseCase>()
        coEvery { transferUseCase.invoke(any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            throw CancellationException()
        }
        val firstVm = createViewModel(handle, listOf(sourceWallet, targetWallet), transferUseCase)

        firstVm.prepareTransferDraft()
        firstVm.executeTransfer()
        runCurrent()

        assertThat(firstVm.form.value).isEqualTo(TransferFormState())
        assertThat(createViewModel(handle).form.value).isEqualTo(TransferFormState())
    }

    private suspend fun QuickTransferViewModel.prepareTransferDraft() {
        wallets.first { it.isNotEmpty() }
        open(fromWalletId = 10L)
        onToWalletChanged(20L)
        onAmountChanged("250000")
        onNoteChanged("Quỹ chung")
    }

    private fun createViewModel(
        savedStateHandle: SavedStateHandle,
        wallets: List<Wallet> = emptyList(),
        transferBetweenWalletsUseCase: TransferBetweenWalletsUseCase = mockk(relaxed = true),
    ): QuickTransferViewModel {
        val context = mockk<Context>(relaxed = true) {
            every { getString(R.string.transfer_note_default) } returns "Chuyển tiền"
            every { getString(R.string.transfer_note_to, any(), any()) } returns "Chuyển đến ví"
            every { getString(R.string.transfer_note_from, any(), any()) } returns "Nhận từ ví"
            every { getString(R.string.feedback_transfer_success) } returns "Đã chuyển tiền giữa ví"
        }
        return QuickTransferViewModel(
            context = context,
            walletRepository = mockk<WalletRepository> { every { observeAll() } returns flowOf(wallets) },
            transactionRepository = mockk<TransactionRepository> {
                every { observeWalletStats(any(), any()) } returns flowOf(emptyList())
            },
            transferBetweenWalletsUseCase = transferBetweenWalletsUseCase,
            currencyRateRepository = mockk<CurrencyRateRepository> {
                coEvery { getVndRates() } returns CurrencyRateSnapshot("VND", emptyMap(), "", 0L)
            },
            savedStateHandle = savedStateHandle,
        )
    }
}
