package com.notepay.feature.assets.main

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import com.notepay.MainDispatcherRule
import com.notepay.R
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.data.remote.CurrencyRateRepository
import com.notepay.data.remote.CurrencyRateSnapshot
import com.notepay.domain.model.Wallet
import com.notepay.domain.money.Money
import com.notepay.domain.repository.TransactionRepository
import com.notepay.domain.repository.WalletRepository
import com.notepay.domain.shared.SharedWalletPermissionDeniedException
import com.notepay.domain.usecase.TransferBetweenWalletsUseCase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import java.math.BigDecimal

@OptIn(ExperimentalCoroutinesApi::class)
class QuickTransferViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val context: Context = mockk(relaxed = true) {
        every { getString(R.string.transfer_note_default) } returns "Chuyển tiền"
        every { getString(R.string.transfer_note_to, any(), any()) } returns "Chuyển đến ví"
        every { getString(R.string.transfer_note_from, any(), any()) } returns "Nhận từ ví"
        every { getString(R.string.feedback_transfer_success) } returns "Đã chuyển tiền giữa ví"
    }
    private val cashWallet = Wallet(
        id = 1L,
        name = "Tiền mặt",
        initialBalance = Money.fromMajorUnit(1_000_000L),
        iconKey = "cash",
        colorKey = "primary",
    )
    private val bankWallet = Wallet(
        id = 2L,
        name = "Ngân hàng",
        initialBalance = Money.fromMajorUnit(2_000_000L),
        iconKey = "bank",
        colorKey = "primary",
    )

    private fun createViewModel(
        transferUseCase: TransferBetweenWalletsUseCase = mockk(relaxed = true),
        walletsFlow: Flow<List<Wallet>> = flowOf(listOf(cashWallet, bankWallet)),
        savedStateHandle: SavedStateHandle = SavedStateHandle(),
        rates: Map<String, BigDecimal> = emptyMap(),
    ): QuickTransferViewModel {
        val walletRepo = mockk<WalletRepository> {
            every { observeAll() } returns walletsFlow
        }
        val txRepo = mockk<TransactionRepository> {
            every { observeWalletStats(any(), any()) } returns flowOf(emptyList())
        }
        val ratesRepo = mockk<CurrencyRateRepository> {
            coEvery { getVndRates() } returns CurrencyRateSnapshot("VND", rates, "", 0L)
        }
        return QuickTransferViewModel(
            context = context,
            walletRepository = walletRepo,
            transactionRepository = txRepo,
            transferBetweenWalletsUseCase = transferUseCase,
            currencyRateRepository = ratesRepo,
            savedStateHandle = savedStateHandle,
        )
    }

    @Test
    fun `open picks distinct source and target wallets and avoids same-wallet pair`() = runTest {
        val viewModel = createViewModel()
        viewModel.wallets.test {
            var loaded = awaitItem()
            while (loaded.isEmpty()) {
                loaded = awaitItem()
            }
            viewModel.open()
            val opened = viewModel.form.value
            assertThat(opened.isVisible).isTrue()
            assertThat(opened.fromWalletId).isEqualTo(1L)
            assertThat(opened.toWalletId).isEqualTo(2L)

            viewModel.onFromWalletChanged(2L)
            val swapped = viewModel.form.value
            assertThat(swapped.fromWalletId).isEqualTo(2L)
            assertThat(swapped.toWalletId).isEqualTo(1L)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `executeTransfer invokes use case and emits success feedback`() = runTest {
        val transferUseCase = mockk<TransferBetweenWalletsUseCase>()
        coEvery {
            transferUseCase.invoke(any(), any(), any(), any(), any(), any(), any(), any())
        } returns Result.success(Unit)
        val viewModel = createViewModel(transferUseCase)
        viewModel.wallets.test {
            var loaded = awaitItem()
            while (loaded.isEmpty()) {
                loaded = awaitItem()
            }
            viewModel.open()
            viewModel.onAmountChanged("50000")

            viewModel.feedback.test {
                viewModel.executeTransfer()
                runCurrent()
                val feedback = awaitItem()
                assertThat(feedback.type).isEqualTo(FeedbackType.Success)
                assertThat(viewModel.form.value.isVisible).isFalse()
            }
            coVerify(exactly = 1) {
                transferUseCase(
                    fromWalletId = 1L,
                    toWalletId = 2L,
                    amount = Money.fromMajorUnit(50_000L),
                    outgoingNote = any(),
                    incomingNote = any(),
                    occurredAt = any(),
                    incomingAmount = Money.fromMajorUnit(50_000L),
                    rates = any(),
                )
            }
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `executeTransfer failure keeps sheet open with Failed submitError`() = runTest {
        val transferUseCase = mockk<TransferBetweenWalletsUseCase>()
        coEvery {
            transferUseCase.invoke(any(), any(), any(), any(), any(), any(), any(), any())
        } returns Result.failure(IllegalStateException("db err"))
        val viewModel = createViewModel(transferUseCase)
        viewModel.wallets.test {
            var loaded = awaitItem()
            while (loaded.isEmpty()) {
                loaded = awaitItem()
            }
            viewModel.open()
            viewModel.onAmountChanged("25000")
            viewModel.executeTransfer()
            runCurrent()

            assertThat(viewModel.form.value.isVisible).isTrue()
            assertThat(viewModel.form.value.submitError).isEqualTo(TransferError.Failed)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `executeTransfer maps SharedWalletPermissionDeniedException to PermissionDenied`() = runTest {
        val transferUseCase = mockk<TransferBetweenWalletsUseCase>()
        coEvery {
            transferUseCase.invoke(any(), any(), any(), any(), any(), any(), any(), any())
        } returns Result.failure(SharedWalletPermissionDeniedException())
        val viewModel = createViewModel(transferUseCase)
        viewModel.wallets.test {
            var loaded = awaitItem()
            while (loaded.isEmpty()) {
                loaded = awaitItem()
            }
            viewModel.open()
            viewModel.onAmountChanged("25000")
            viewModel.executeTransfer()
            runCurrent()

            assertThat(viewModel.form.value.isVisible).isTrue()
            assertThat(viewModel.form.value.submitError).isEqualTo(TransferError.PermissionDenied)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `cross-currency USD input sanitizes decimals, converts incomingAmount, and strips decimals on switch to VND`() = runTest {
        val usdWallet = cashWallet.copy(id = 1L, name = "USD", currencyCode = "USD")
        val vndWallet = bankWallet.copy(id = 2L, name = "VND", currencyCode = "VND")
        val rates = mapOf("USD" to BigDecimal("0.00004"))
        val transferUseCase = mockk<TransferBetweenWalletsUseCase>()
        coEvery {
            transferUseCase.invoke(any(), any(), any(), any(), any(), any(), any(), any())
        } returns Result.success(Unit)
        val viewModel = createViewModel(
            transferUseCase = transferUseCase,
            walletsFlow = flowOf(listOf(usdWallet, vndWallet)),
            rates = rates,
        )
        viewModel.wallets.test {
            var loaded = awaitItem()
            while (loaded.isEmpty()) {
                loaded = awaitItem()
            }
            viewModel.open(fromWalletId = 1L)
            viewModel.onAmountChanged("12,509")
            assertThat(viewModel.form.value.amountInput).isEqualTo("12.50")

            viewModel.onFromWalletChanged(2L)
            assertThat(viewModel.form.value.amountInput).isEqualTo("12")

            viewModel.onFromWalletChanged(1L)
            viewModel.onAmountChanged("12.50")
            viewModel.executeTransfer()
            runCurrent()

            coVerify(exactly = 1) {
                transferUseCase(
                    fromWalletId = 1L,
                    toWalletId = 2L,
                    amount = Money(1_250L),
                    outgoingNote = any(),
                    incomingNote = any(),
                    occurredAt = any(),
                    incomingAmount = Money(31_250_000L),
                    rates = rates,
                )
            }
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `wallet snapshot waits for the first emission and treats an empty list as loaded`() = runTest {
        val walletEmission = kotlinx.coroutines.CompletableDeferred<List<Wallet>>()
        val viewModel = createViewModel(walletsFlow = flow { emit(walletEmission.await()) })

        viewModel.walletSnapshot.test {
            assertThat(awaitItem().isLoaded).isFalse()

            walletEmission.complete(emptyList())
            runCurrent()

            val loaded = awaitItem()
            assertThat(loaded.isLoaded).isTrue()
            assertThat(loaded.wallets).isEmpty()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `wallet snapshot settles after a repository error`() = runTest {
        val allowFailure = CompletableDeferred<Unit>()
        val viewModel = createViewModel(walletsFlow = flow {
            allowFailure.await()
            throw IllegalStateException("wallet read failed")
        })

        viewModel.walletSnapshot.test {
            assertThat(awaitItem().isLoaded).isFalse()
            allowFailure.complete(Unit)
            runCurrent()

            val loaded = awaitItem()
            assertThat(loaded.isLoaded).isTrue()
            assertThat(loaded.wallets).isEmpty()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `open before wallets load populates default wallets once snapshot emits`() = runTest {
        val walletEmission = CompletableDeferred<List<Wallet>>()
        val viewModel = createViewModel(walletsFlow = flow { emit(walletEmission.await()) })
        viewModel.open()

        viewModel.walletSnapshot.test {
            assertThat(awaitItem().isLoaded).isFalse()

            walletEmission.complete(listOf(cashWallet, bankWallet))
            runCurrent()

            val loaded = awaitItem()
            assertThat(loaded.isLoaded).isTrue()
            assertThat(viewModel.form.value.fromWalletId).isEqualTo(cashWallet.id)
            assertThat(viewModel.form.value.toWalletId).isEqualTo(bankWallet.id)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `loading wallets preserves restored saved state selection`() = runTest {
        val handle = SavedStateHandle()
        val first = createViewModel(savedStateHandle = handle)
        first.open()
        first.onFromWalletChanged(bankWallet.id)
        first.onToWalletChanged(cashWallet.id)

        val walletEmission = CompletableDeferred<List<Wallet>>()
        val restored = createViewModel(
            walletsFlow = flow { emit(walletEmission.await()) },
            savedStateHandle = handle,
        )
        restored.walletSnapshot.test {
            assertThat(awaitItem().isLoaded).isFalse()
            walletEmission.complete(listOf(cashWallet, bankWallet))
            runCurrent()

            assertThat(awaitItem().isLoaded).isTrue()
            assertThat(restored.form.value.fromWalletId).isEqualTo(bankWallet.id)
            assertThat(restored.form.value.toWalletId).isEqualTo(cashWallet.id)
            cancelAndIgnoreRemainingEvents()
        }
    }
}
