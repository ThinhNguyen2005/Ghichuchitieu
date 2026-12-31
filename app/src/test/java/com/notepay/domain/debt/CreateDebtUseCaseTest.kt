package com.notepay.domain.debt

import com.google.common.truth.Truth.assertThat
import com.notepay.domain.model.Category
import com.notepay.domain.model.Debt
import com.notepay.domain.model.DebtCreationResult
import com.notepay.domain.model.DebtType
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.money.Money
import com.notepay.domain.repository.DebtRepository
import com.notepay.domain.shared.SharedWalletPermissionDeniedException
import com.notepay.domain.usecase.AddTransactionUseCase
import com.notepay.domain.usecase.debt.CreateDebtUseCase
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertFailsWith
import kotlin.time.Clock

@OptIn(ExperimentalCoroutinesApi::class)
class CreateDebtUseCaseTest {

    private val debtRepo = mockk<DebtRepository>()
    private val addTransactionUseCase = mockk<AddTransactionUseCase>()
    private val dispatcher = StandardTestDispatcher()
    private val useCase = CreateDebtUseCase(debtRepo, addTransactionUseCase, dispatcher)

    @Test
    fun `create lend debt without wallet sync inserts debt only`() = runTest(dispatcher) {
        val debt = Debt(
            id = 0L,
            personName = "Nguyen Van A",
            phoneNumber = "0901234567",
            type = DebtType.LEND,
            originalAmount = Money(500_000_00L),
            walletId = 1L,
            createdAt = Clock.System.now(),
            dueDate = null,
            note = "Cho muon tien cafe",
            isSettled = false,
        )

        coEvery { debtRepo.createDebtAtomically(debt, "draft", null) } returns DebtCreationResult(101L, created = true)

        val result = useCase(debt, "draft", syncWithWallet = false)

        assertThat(result.isSuccess).isTrue()
        assertThat(result.getOrNull()).isEqualTo(101L)
        coVerify(exactly = 1) { debtRepo.createDebtAtomically(debt, "draft", null) }
        coVerify(exactly = 0) { debtRepo.upsertDebt(any()) }
        coVerify(exactly = 0) { addTransactionUseCase.invokeInTransaction(any(), deferWidgetRefresh = true) }
        coVerify(exactly = 0) { addTransactionUseCase.afterTransactionCommitted(any()) }
    }

    @Test
    fun `create lend debt with wallet sync creates expense transaction atomically`() = runTest(dispatcher) {
        val debt = Debt(
            id = 0L,
            personName = "Tran Thi B",
            phoneNumber = null,
            type = DebtType.LEND,
            originalAmount = Money(1_000_000_00L),
            walletId = 2L,
            createdAt = Clock.System.now(),
            dueDate = null,
            note = "Vay tien mua sach",
            isSettled = false,
        )

        val txSlot = slot<Transaction>()
        coEvery { addTransactionUseCase.invokeInTransaction(capture(txSlot), deferWidgetRefresh = true) } returns 55L
        coEvery { addTransactionUseCase.afterTransactionCommitted(any()) } just Runs
        coEvery { debtRepo.createDebtAtomically(debt, "draft", any()) } coAnswers {
            thirdArg<suspend () -> Unit>().invoke()
            DebtCreationResult(102L, created = true)
        }

        val result = useCase(debt, "draft", syncWithWallet = true, transactionNote = "Cho vay: Tran Thi B (Vay tien mua sach)")

        assertThat(result.isSuccess).isTrue()
        assertThat(result.getOrNull()).isEqualTo(102L)
        coVerify(exactly = 1) { debtRepo.createDebtAtomically(debt, "draft", any()) }
        coVerify(exactly = 1) { addTransactionUseCase.invokeInTransaction(any(), deferWidgetRefresh = true) }
        coVerify(exactly = 1) { addTransactionUseCase.afterTransactionCommitted(txSlot.captured) }

        val createdTx = txSlot.captured
        assertThat(createdTx.type).isEqualTo(TransactionType.EXPENSE)
        assertThat(createdTx.category).isEqualTo(Category.BILL)
        assertThat(createdTx.walletId).isEqualTo(2L)
        assertThat(createdTx.amount).isEqualTo(Money(1_000_000_00L))
        assertThat(createdTx.note).isEqualTo("Cho vay: Tran Thi B (Vay tien mua sach)")
    }

    @Test
    fun `create borrow debt with wallet sync creates income transaction atomically`() = runTest(dispatcher) {
        val debt = Debt(
            id = 0L,
            personName = "Le Van C",
            phoneNumber = null,
            type = DebtType.BORROW,
            originalAmount = Money(2_000_000_00L),
            walletId = 3L,
            createdAt = Clock.System.now(),
            dueDate = null,
            note = "Muon tien sua xe",
            isSettled = false,
        )

        val txSlot = slot<Transaction>()
        coEvery { addTransactionUseCase.invokeInTransaction(capture(txSlot), deferWidgetRefresh = true) } returns 56L
        coEvery { addTransactionUseCase.afterTransactionCommitted(any()) } just Runs
        coEvery { debtRepo.createDebtAtomically(debt, "draft", any()) } coAnswers {
            thirdArg<suspend () -> Unit>().invoke()
            DebtCreationResult(103L, created = true)
        }

        val result = useCase(debt, "draft", syncWithWallet = true, transactionNote = "Đi vay: Le Van C (Muon tien sua xe)")

        assertThat(result.isSuccess).isTrue()
        assertThat(result.getOrNull()).isEqualTo(103L)
        coVerify(exactly = 1) { addTransactionUseCase.afterTransactionCommitted(txSlot.captured) }

        val createdTx = txSlot.captured
        assertThat(createdTx.type).isEqualTo(TransactionType.INCOME)
        assertThat(createdTx.category).isEqualTo(Category.INCOME_OTHER)
        assertThat(createdTx.walletId).isEqualTo(3L)
        assertThat(createdTx.amount).isEqualTo(Money(2_000_000_00L))
        assertThat(createdTx.note).isEqualTo("Đi vay: Le Van C (Muon tien sua xe)")
    }

    @Test
    fun `propagates failure when invokeInTransaction throws and skips post-commit hook`() = runTest(dispatcher) {
        val debt = Debt(
            id = 0L,
            personName = "Viewer User",
            phoneNumber = null,
            type = DebtType.LEND,
            originalAmount = Money(300_000_00L),
            walletId = 4L,
            createdAt = Clock.System.now(),
            dueDate = null,
            note = "",
            isSettled = false,
        )

        coEvery { addTransactionUseCase.invokeInTransaction(any(), deferWidgetRefresh = true) } throws
            SharedWalletPermissionDeniedException("viewer cannot add")
        coEvery { debtRepo.createDebtAtomically(debt, "draft", any()) } coAnswers {
            thirdArg<suspend () -> Unit>().invoke()
            DebtCreationResult(104L, created = true)
        }

        val result = useCase(debt, "draft", syncWithWallet = true, transactionNote = "Cho vay")

        assertThat(result.isFailure).isTrue()
        assertThat(result.exceptionOrNull()).isInstanceOf(SharedWalletPermissionDeniedException::class.java)
        coVerify(exactly = 0) { debtRepo.upsertDebt(any()) }
        coVerify(exactly = 0) { addTransactionUseCase.afterTransactionCommitted(any()) }
    }

    @Test
    fun `post commit failure keeps the saved id and replay skips hooks`() = runTest(dispatcher) {
        val debt = Debt(
            personName = "Synthetic",
            type = DebtType.LEND,
            originalAmount = Money(500L),
            walletId = 1L,
            createdAt = Clock.System.now(),
        )
        coEvery { debtRepo.createDebtAtomically(debt, "draft", any()) } returnsMany listOf(
            DebtCreationResult(42L, created = true),
            DebtCreationResult(42L, created = false),
        )
        coEvery { addTransactionUseCase.afterTransactionCommitted(any()) } throws IllegalStateException("deferred sync")
        repeat(2) {
            assertThat(useCase(debt, "draft", syncWithWallet = true).getOrThrow()).isEqualTo(42L)
        }
        coVerify(exactly = 1) { addTransactionUseCase.afterTransactionCommitted(any()) }
    }

    @Test
    fun `post commit cancellation and fatal errors propagate`() = runTest(dispatcher) {
        val debt = Debt(
            personName = "Synthetic",
            type = DebtType.LEND,
            originalAmount = Money(500L),
            walletId = 1L,
            createdAt = Clock.System.now(),
        )
        coEvery { debtRepo.createDebtAtomically(debt, any(), any()) } returns DebtCreationResult(42L, created = true)
        coEvery { addTransactionUseCase.afterTransactionCommitted(any()) } throws CancellationException()
        assertFailsWith<CancellationException> { useCase(debt, "cancelled", syncWithWallet = true) }
        coEvery { addTransactionUseCase.afterTransactionCommitted(any()) } throws AssertionError("fatal")
        assertFailsWith<AssertionError> { useCase(debt, "fatal", syncWithWallet = true) }
    }

    @Test
    fun `preserves CancellationException when cancelled`() = runTest(dispatcher) {
        val debt = Debt(
            id = 0L,
            personName = "Pham D",
            phoneNumber = null,
            type = DebtType.LEND,
            originalAmount = Money(100_000_00L),
            walletId = null,
            createdAt = Clock.System.now(),
            dueDate = null,
            note = "",
            isSettled = false,
        )

        coEvery { debtRepo.createDebtAtomically(debt, "draft", null) } throws CancellationException("coroutine cancelled")

        assertFailsWith<CancellationException> {
            useCase(debt, "draft", syncWithWallet = false)
        }
    }
}
