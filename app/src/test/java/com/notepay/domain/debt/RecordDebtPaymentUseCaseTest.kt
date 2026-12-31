package com.notepay.domain.debt

import com.google.common.truth.Truth.assertThat
import com.notepay.domain.model.Category
import com.notepay.domain.model.Debt
import com.notepay.domain.model.DebtPayment
import com.notepay.domain.model.DebtType
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.money.Money
import com.notepay.domain.repository.DebtRepository
import com.notepay.domain.shared.SharedWalletPermissionDeniedException
import com.notepay.domain.usecase.AddTransactionUseCase
import com.notepay.domain.usecase.debt.RecordDebtPaymentUseCase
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
class RecordDebtPaymentUseCaseTest {

    private val debtRepo = mockk<DebtRepository>()
    private val addTransactionUseCase = mockk<AddTransactionUseCase>()
    private val dispatcher = StandardTestDispatcher()
    private val useCase = RecordDebtPaymentUseCase(debtRepo, addTransactionUseCase, dispatcher)

    @Test
    fun `repay lend debt with wallet sync creates income transaction atomically`() = runTest(dispatcher) {
        val debt = Debt(
            id = 10L,
            personName = "Minh Tri",
            phoneNumber = null,
            type = DebtType.LEND,
            originalAmount = Money(1_000_000_00L),
            walletId = 1L,
            createdAt = Clock.System.now(),
            dueDate = null,
            note = "",
            isSettled = false,
        )

        val payment = DebtPayment(
            id = 0L,
            debtId = 10L,
            amount = Money(400_000_00L),
            walletId = 1L,
            paidAt = Clock.System.now(),
            note = "Tra dot 1",
        )

        val txSlot = slot<Transaction>()
        var createdTxId: Long? = null
        coEvery { addTransactionUseCase.invokeInTransaction(capture(txSlot), deferWidgetRefresh = true) } returns 99L
        coEvery { addTransactionUseCase.afterTransactionCommitted(any()) } just Runs
        coEvery { debtRepo.recordPaymentAtomically(payment, any()) } coAnswers {
            createdTxId = secondArg<suspend () -> Long>().invoke()
            201L
        }

        val result = useCase(debt, payment, syncWithWallet = true, transactionNote = "Thu nợ từ Minh Tri (Tra dot 1)")

        assertThat(result.isSuccess).isTrue()
        assertThat(result.getOrNull()).isEqualTo(201L)
        assertThat(createdTxId).isEqualTo(99L)

        val tx = txSlot.captured
        assertThat(tx.type).isEqualTo(TransactionType.INCOME)
        assertThat(tx.category).isEqualTo(Category.INCOME_OTHER)
        assertThat(tx.amount).isEqualTo(Money(400_000_00L))
        assertThat(tx.note).isEqualTo("Thu nợ từ Minh Tri (Tra dot 1)")

        coVerify(exactly = 1) { debtRepo.recordPaymentAtomically(payment, any()) }
        coVerify(exactly = 1) { addTransactionUseCase.afterTransactionCommitted(tx) }
    }

    @Test
    fun `repay borrow debt with wallet sync creates expense transaction atomically`() = runTest(dispatcher) {
        val debt = Debt(
            id = 20L,
            personName = "Anh Hoang",
            phoneNumber = null,
            type = DebtType.BORROW,
            originalAmount = Money(5_000_000_00L),
            walletId = 2L,
            createdAt = Clock.System.now(),
            dueDate = null,
            note = "",
            isSettled = false,
        )

        val payment = DebtPayment(
            id = 0L,
            debtId = 20L,
            amount = Money(2_500_000_00L),
            walletId = 2L,
            paidAt = Clock.System.now(),
            note = "Tra nua tien",
        )

        val txSlot = slot<Transaction>()
        coEvery { addTransactionUseCase.invokeInTransaction(capture(txSlot), deferWidgetRefresh = true) } returns 100L
        coEvery { addTransactionUseCase.afterTransactionCommitted(any()) } just Runs
        coEvery { debtRepo.recordPaymentAtomically(payment, any()) } coAnswers {
            secondArg<suspend () -> Long>().invoke()
            202L
        }

        val result = useCase(debt, payment, syncWithWallet = true, transactionNote = "Trả nợ cho Anh Hoang (Tra nua tien)")

        assertThat(result.isSuccess).isTrue()
        assertThat(result.getOrNull()).isEqualTo(202L)
        coVerify(exactly = 1) { addTransactionUseCase.afterTransactionCommitted(txSlot.captured) }

        val tx = txSlot.captured
        assertThat(tx.type).isEqualTo(TransactionType.EXPENSE)
        assertThat(tx.category).isEqualTo(Category.BILL)
        assertThat(tx.amount).isEqualTo(Money(2_500_000_00L))
        assertThat(tx.note).isEqualTo("Trả nợ cho Anh Hoang (Tra nua tien)")
    }

    @Test
    fun `payment without wallet sync records payment directly without transaction`() = runTest(dispatcher) {
        val debt = Debt(
            id = 30L,
            personName = "Quang Huy",
            phoneNumber = null,
            type = DebtType.LEND,
            originalAmount = Money(200_000_00L),
            walletId = null,
            createdAt = Clock.System.now(),
            dueDate = null,
            note = "",
            isSettled = false,
        )

        val payment = DebtPayment(
            id = 0L,
            debtId = 30L,
            amount = Money(200_000_00L),
            walletId = null,
            paidAt = Clock.System.now(),
            note = "Tien mat trao tay",
        )

        coEvery { debtRepo.recordPayment(any()) } returns 203L

        val result = useCase(debt, payment, syncWithWallet = false)

        assertThat(result.isSuccess).isTrue()
        assertThat(result.getOrNull()).isEqualTo(203L)
        coVerify(exactly = 0) { debtRepo.recordPaymentAtomically(any(), any()) }
        coVerify(exactly = 0) { addTransactionUseCase.invokeInTransaction(any(), deferWidgetRefresh = true) }
        coVerify(exactly = 0) { addTransactionUseCase.afterTransactionCommitted(any()) }
        coVerify(exactly = 1) { debtRepo.recordPayment(payment) }
    }

    @Test
    fun `propagates failure when invokeInTransaction throws instead of recording unlinked payment`() =
        runTest(dispatcher) {
            val debt = Debt(
                id = 50L,
                personName = "Viewer Shared",
                phoneNumber = null,
                type = DebtType.BORROW,
                originalAmount = Money(500_000_00L),
                walletId = 5L,
                createdAt = Clock.System.now(),
                dueDate = null,
                note = "",
                isSettled = false,
            )

            val payment = DebtPayment(
                id = 0L,
                debtId = 50L,
                amount = Money(250_000_00L),
                walletId = 5L,
                paidAt = Clock.System.now(),
                note = "Tra no",
            )

            coEvery { addTransactionUseCase.invokeInTransaction(any(), deferWidgetRefresh = true) } throws
                SharedWalletPermissionDeniedException("viewer cannot add")
            coEvery { debtRepo.recordPaymentAtomically(payment, any()) } coAnswers {
                secondArg<suspend () -> Long>().invoke()
                205L
            }

            val result = useCase(debt, payment, syncWithWallet = true, transactionNote = "Trả nợ")

            assertThat(result.isFailure).isTrue()
            assertThat(result.exceptionOrNull()).isInstanceOf(SharedWalletPermissionDeniedException::class.java)
            coVerify(exactly = 0) { debtRepo.recordPayment(any()) }
            coVerify(exactly = 0) { addTransactionUseCase.afterTransactionCommitted(any()) }
        }

    @Test
    fun `preserves CancellationException`() = runTest(dispatcher) {
        val debt = Debt(
            id = 40L,
            personName = "Duc",
            phoneNumber = null,
            type = DebtType.LEND,
            originalAmount = Money(50_000_00L),
            walletId = null,
            createdAt = Clock.System.now(),
            dueDate = null,
            note = "",
            isSettled = false,
        )

        val payment = DebtPayment(
            id = 0L,
            debtId = 40L,
            amount = Money(50_000_00L),
            walletId = null,
            paidAt = Clock.System.now(),
            note = "",
        )

        coEvery { debtRepo.recordPayment(any()) } throws CancellationException("cancelled")

        assertFailsWith<CancellationException> {
            useCase(debt, payment, syncWithWallet = false)
        }
    }
}
