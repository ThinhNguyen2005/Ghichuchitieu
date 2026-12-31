package com.notepay.feature.transaction.form

import android.content.Context
import com.google.common.truth.Truth.assertThat
import com.notepay.R
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.domain.model.Category
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.model.Wallet
import com.notepay.domain.model.WalletStats
import com.notepay.domain.money.Money
import com.notepay.domain.repository.TransactionRepository
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import java.math.BigInteger
import kotlin.time.Instant
import org.junit.Test

class BudgetThresholdAlertCheckerTest {

    private val context: Context = mockk {
        every { getString(R.string.budget_followup_warning_format, "Ví chính", BigInteger.valueOf(80L)) } returns "80% warning"
        every { getString(R.string.budget_followup_warning_format, "Ví chính", BigInteger.valueOf(99L)) } returns "99% warning"
        every { getString(R.string.budget_followup_exceeded_format, "Ví chính", BigInteger.valueOf(100L)) } returns "100% exceeded"
        every { getString(R.string.budget_followup_exceeded_format, "Ví chính", BigInteger.valueOf(125L)) } returns "125% exceeded"
    }

    private val wallet = Wallet(
        id = 1L,
        name = "Ví chính",
        initialBalance = Money.ZERO,
        iconKey = "cash",
        colorKey = "primary",
        budgetLimit = Money.fromMajorUnit(1_000_000L),
    )

    @Test
    fun `evaluatePercentage covers under-80 80 99 100 and over-100 thresholds`() {
        val budget = 1_000_000_00L
        assertThat(BudgetThresholdAlertChecker.evaluatePercentage(context, "Ví chính", 790_000_00L, budget)).isNull()

        val at80 = BudgetThresholdAlertChecker.evaluatePercentage(context, "Ví chính", 800_000_00L, budget)
        assertThat(at80?.type).isEqualTo(FeedbackType.Warning)
        assertThat(at80?.message).isEqualTo("80% warning")

        val at99 = BudgetThresholdAlertChecker.evaluatePercentage(context, "Ví chính", 990_000_00L, budget)
        assertThat(at99?.message).isEqualTo("99% warning")

        val at100 = BudgetThresholdAlertChecker.evaluatePercentage(context, "Ví chính", 1_000_000_00L, budget)
        assertThat(at100?.message).isEqualTo("100% exceeded")

        val at125 = BudgetThresholdAlertChecker.evaluatePercentage(context, "Ví chính", 1_250_000_00L, budget)
        assertThat(at125?.message).isEqualTo("125% exceeded")
    }

    @Test
    fun `large exact integer amounts still hit each threshold without overflow`() {
        val limit = 1_000_000_000_000_000_000L
        assertThat(BudgetThresholdAlertChecker.evaluatePercentage(context, "Ví chính", 799_999_999_999_999_999L, limit))
            .isNull()
        assertThat(BudgetThresholdAlertChecker.evaluatePercentage(context, "Ví chính", 800_000_000_000_000_000L, limit)?.message)
            .isEqualTo("80% warning")
        assertThat(BudgetThresholdAlertChecker.evaluatePercentage(context, "Ví chính", limit - 1, limit)?.message)
            .isEqualTo("99% warning")
        assertThat(BudgetThresholdAlertChecker.evaluatePercentage(context, "Ví chính", limit, limit)?.message)
            .isEqualTo("100% exceeded")
    }

    @Test
    fun `percentage above Int and Long range remains exact`() {
        val expected = BigInteger("922337203685477580700")
        every { context.getString(R.string.budget_followup_exceeded_format, "Ví chính", expected) } returns "huge exceeded"

        val result = BudgetThresholdAlertChecker.evaluatePercentage(context, "Ví chính", Long.MAX_VALUE, 1L)
        assertThat(result?.type).isEqualTo(FeedbackType.Warning)
        assertThat(result?.message).isEqualTo("huge exceeded")
        verify(exactly = 1) { context.getString(R.string.budget_followup_exceeded_format, "Ví chính", expected) }
        assertThat(BudgetThresholdAlertChecker.evaluatePercentage(context, "Ví chính", Long.MIN_VALUE, 1L)).isNull()
        assertThat(BudgetThresholdAlertChecker.evaluatePercentage(context, "Ví chính", 1L, 0L)).isNull()
    }

    @Test
    fun `evaluate ignores income transactions even when wallet has budget limit`() = runTest {
        val txRepo = mockk<TransactionRepository>(relaxed = true)
        val incomeTx = Transaction(
            amount = Money.fromMajorUnit(2_000_000L),
            type = TransactionType.INCOME,
            category = Category.SALARY,
            note = "Salary",
            occurredAt = Instant.fromEpochMilliseconds(1_000L),
            walletId = 1L,
        )

        val result = BudgetThresholdAlertChecker.evaluate(context, txRepo, incomeTx, wallet)
        assertThat(result).isNull()
        verify(exactly = 0) { txRepo.observeWalletStats(any(), any()) }
    }

    @Test
    fun `evaluate queries wallet stats for expense and returns exceeded warning`() = runTest {
        val txRepo = mockk<TransactionRepository> {
            every { observeWalletStats(any(), any()) } returns flowOf(
                listOf(
                    WalletStats(
                        walletId = 1L,
                        allTimeIncome = Money.ZERO,
                        allTimeExpense = Money.fromMajorUnit(1_000_000L),
                        currentMonthIncome = Money.ZERO,
                        currentMonthExpense = Money.fromMajorUnit(1_000_000L),
                        txCount = 1,
                    ),
                ),
            )
        }
        val expenseTx = Transaction(
            amount = Money.fromMajorUnit(100_000L),
            type = TransactionType.EXPENSE,
            category = Category.FOOD,
            note = "Lunch",
            occurredAt = Instant.fromEpochMilliseconds(1_000L),
            walletId = 1L,
        )

        val result = BudgetThresholdAlertChecker.evaluate(context, txRepo, expenseTx, wallet)
        assertThat(result?.message).isEqualTo("100% exceeded")
    }
}
