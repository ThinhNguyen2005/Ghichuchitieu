package com.notepay.domain.usecase

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import com.notepay.domain.model.Category
import com.notepay.domain.model.TestTransactionFactory
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.money.Money
import com.notepay.domain.repository.TransactionRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GetMonthlySummaryUseCaseTest {

    private val transactionRepo = mockk<TransactionRepository>()
    private val useCase = GetMonthlySummaryUseCase(transactionRepo)

    @Test
    fun `empty month returns zero summary`() = runTest {
        every { transactionRepo.observeByMonth(2026, 6) } returns flowOf(emptyList())

        useCase(2026, 6).test {
            val summary = awaitItem()
            assertThat(summary.totalIncome).isEqualTo(Money.ZERO)
            assertThat(summary.totalExpense).isEqualTo(Money.ZERO)
            assertThat(summary.balance).isEqualTo(Money.ZERO)
            assertThat(summary.byCategory).isEmpty()
            assertThat(summary.transactionCount).isEqualTo(0)
            awaitComplete()
        }
    }

    @Test
    fun `mixed transactions are correctly aggregated`() = runTest {
        val txs: List<Transaction> = listOf(
            TestTransactionFactory.income(amount = Money(5_000_000_00)),
            TestTransactionFactory.expense(
                amount = Money(50_000_00),
                category = Category.FOOD,
            ),
            TestTransactionFactory.expense(
                amount = Money(30_000_00),
                category = Category.FOOD,
            ),
            TestTransactionFactory.expense(
                amount = Money(20_000_00),
                category = Category.TRANSPORT,
            ),
        )
        every { transactionRepo.observeByMonth(2026, 6) } returns flowOf(txs)

        useCase(2026, 6).test {
            val s = awaitItem()
            assertThat(s.totalIncome).isEqualTo(Money(5_000_000_00))
            assertThat(s.totalExpense).isEqualTo(Money(100_000_00))
            assertThat(s.balance).isEqualTo(Money(4_900_000_00))
            assertThat(s.byCategory[Category.FOOD]).isEqualTo(Money(80_000_00))
            assertThat(s.byCategory[Category.TRANSPORT]).isEqualTo(Money(20_000_00))
            assertThat(s.transactionCount).isEqualTo(4)
            awaitComplete()
        }
    }

    @Test
    fun `income categories are excluded from byCategory`() = runTest {
        val txs: List<Transaction> = listOf(
            TestTransactionFactory.income(amount = Money(1_000_00), category = Category.SALARY),
            TestTransactionFactory.expense(amount = Money(50_00), category = Category.FOOD),
        )
        every { transactionRepo.observeByMonth(2026, 6) } returns flowOf(txs)

        useCase(2026, 6).test {
            val s = awaitItem()
            assertThat(s.byCategory).doesNotContainKey(Category.SALARY)
            assertThat(s.byCategory).containsKey(Category.FOOD)
            awaitComplete()
        }
    }

    @Test
    fun `walletId filter queries observeByWalletAndMonth`() = runTest {
        val txs: List<Transaction> = listOf(
            TestTransactionFactory.expense(
                amount = Money(50_000_00),
                category = Category.FOOD,
                walletId = 2L,
            ),
        )
        every { transactionRepo.observeByWalletAndMonth(2L, 2026, 6) } returns flowOf(txs)

        useCase(2026, 6, walletId = 2L).test {
            val s = awaitItem()
            assertThat(s.totalExpense).isEqualTo(Money(50_000_00))
            assertThat(s.transactions).containsExactlyElementsIn(txs)
            awaitComplete()
        }
    }

    @Test
    fun `internal transfers are excluded from income expense and category totals`() = runTest {
        val transferOut = TestTransactionFactory.expense(
            amount = Money(10_000_000_00L),
            category = Category.OTHER,
        ).copy(isInternalTransfer = true, transferGroupId = "grp-1")
        val transferIn = TestTransactionFactory.income(
            amount = Money(10_000_000_00L),
            category = Category.OTHER,
        ).copy(isInternalTransfer = true, transferGroupId = "grp-1")
        val lunch = TestTransactionFactory.expense(
            amount = Money(50_000_00L),
            category = Category.FOOD,
        )
        every { transactionRepo.observeByMonth(2026, 6) } returns flowOf(listOf(transferOut, transferIn, lunch))

        useCase(2026, 6).test {
            val summary = awaitItem()
            assertThat(summary.totalIncome).isEqualTo(Money.ZERO)
            assertThat(summary.totalExpense).isEqualTo(Money(50_000_00L))
            assertThat(summary.byCategory).containsExactly(Category.FOOD, Money(50_000_00L))
            assertThat(summary.transactionCount).isEqualTo(3)
            awaitComplete()
        }
    }
}
