package com.notepay.domain.usecase

import com.google.common.truth.Truth.assertThat
import com.notepay.core.platform.notification.BudgetAlertNotifier
import com.notepay.domain.TestData
import com.notepay.domain.model.TestTransactionFactory
import com.notepay.domain.repository.TransactionRepository
import com.notepay.domain.repository.WalletRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.assertFailsWith

@OptIn(ExperimentalCoroutinesApi::class)
class AddTransactionUseCaseTest {

    private val transactionRepo = mockk<TransactionRepository>()
    private val walletRepo = mockk<WalletRepository>()
    private val dispatcher = StandardTestDispatcher()
    private val useCase = AddTransactionUseCase(transactionRepo, walletRepo, dispatcher)

    @Test
    fun `invoke with valid transaction returns success with id`() = runTest(dispatcher) {
        val wallet = TestData.wallet(id = 1L)
        coEvery { walletRepo.getById(1L) } returns wallet
        coEvery { transactionRepo.upsert(any()) } returns 42L

        val result = useCase(TestTransactionFactory.expense(walletId = 1L))

        assertThat(result.isSuccess).isTrue()
        assertThat(result.getOrNull()).isEqualTo(42L)
        coVerify(exactly = 1) { transactionRepo.upsert(any()) }
    }

    @Test
    fun `invoke with non-existent wallet returns failure and skips upsert`() =
        runTest(dispatcher) {
            coEvery { walletRepo.getById(99L) } returns null

            val result = useCase(TestTransactionFactory.expense(walletId = 99L))

            assertThat(result.isFailure).isTrue()
            coVerify(exactly = 0) { transactionRepo.upsert(any()) }
        }

    @Test
    fun `invoke when repository throws returns failure`() = runTest(dispatcher) {
        val wallet = TestData.wallet()
        coEvery { walletRepo.getById(1L) } returns wallet
        coEvery { transactionRepo.upsert(any()) } throws RuntimeException("db locked")

        val result = useCase(TestTransactionFactory.expense())

        assertThat(result.isFailure).isTrue()
        assertThat(result.exceptionOrNull()).hasMessageThat().contains("db locked")
    }

    @Test
    fun `invoke does not swallow coroutine cancellation`() = runTest(dispatcher) {
        coEvery { walletRepo.getById(1L) } throws CancellationException("capture disabled")

        assertFailsWith<CancellationException> {
            useCase(TestTransactionFactory.expense())
        }

        coVerify(exactly = 0) { transactionRepo.upsert(any()) }
    }

    @Test
    fun `invoke runs on injected dispatcher`() = runTest(dispatcher) {
        val wallet = TestData.wallet()
        val io = StandardTestDispatcher(testScheduler, name = "transaction-io")
        assertThat(currentCoroutineContext()[ContinuationInterceptor]).isNotSameInstanceAs(io)
        val isolatedUseCase = AddTransactionUseCase(transactionRepo, walletRepo, io)
        val transaction = TestTransactionFactory.expense()
        coEvery { walletRepo.getById(1L) } coAnswers {
            assertThat(currentCoroutineContext()[ContinuationInterceptor]).isSameInstanceAs(io)
            wallet
        }
        coEvery { transactionRepo.upsert(any()) } coAnswers {
            assertThat(currentCoroutineContext()[ContinuationInterceptor]).isSameInstanceAs(io)
            1L
        }

        val result = isolatedUseCase(transaction)

        assertThat(result.getOrThrow()).isEqualTo(1L)
        coVerify(exactly = 1) { transactionRepo.upsert(transaction) }
    }

    @Test
    fun `invoke with expense triggers budget alert check`() = runTest(dispatcher) {
        val wallet = TestData.wallet()
        val budgetNotifier = mockk<BudgetAlertNotifier>(relaxed = true)
        val useCaseWithNotifier = AddTransactionUseCase(transactionRepo, walletRepo, dispatcher, budgetNotifier)
        coEvery { walletRepo.getById(1L) } returns wallet
        coEvery { transactionRepo.upsert(any()) } returns 1L

        useCaseWithNotifier(TestTransactionFactory.expense(walletId = 1L))

        coVerify(exactly = 1) { budgetNotifier.checkAndNotify(1L) }
    }

    @Test
    fun `invoke with income does not trigger budget alert check`() = runTest(dispatcher) {
        val wallet = TestData.wallet()
        val budgetNotifier = mockk<BudgetAlertNotifier>(relaxed = true)
        val useCaseWithNotifier = AddTransactionUseCase(transactionRepo, walletRepo, dispatcher, budgetNotifier)
        coEvery { walletRepo.getById(1L) } returns wallet
        coEvery { transactionRepo.upsert(any()) } returns 1L

        useCaseWithNotifier(TestTransactionFactory.income(walletId = 1L))

        coVerify(exactly = 0) { budgetNotifier.checkAndNotify(any()) }
    }

    @Test
    fun `budget notification failure still returns committed transaction id`() = runTest(dispatcher) {
        val budgetNotifier = mockk<BudgetAlertNotifier>()
        val useCaseWithNotifier = AddTransactionUseCase(transactionRepo, walletRepo, dispatcher, budgetNotifier)
        coEvery { walletRepo.getById(1L) } returns TestData.wallet()
        coEvery { transactionRepo.upsert(any()) } returns 42L
        coEvery { budgetNotifier.checkAndNotify(1L) } throws IllegalStateException()

        val result = useCaseWithNotifier(TestTransactionFactory.expense(walletId = 1L))

        assertThat(result.getOrNull()).isEqualTo(42L)
        coVerify(exactly = 1) { transactionRepo.upsert(any()) }
    }
}

