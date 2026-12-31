package com.notepay.feature.transaction.form

import android.content.Context
import com.notepay.R
import com.notepay.core.designsystem.feedback.FeedbackDuration
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.model.Wallet
import com.notepay.domain.repository.TransactionRepository
import com.notepay.feature.assets.main.assetsPeriodAt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.datetime.TimeZone
import java.math.BigInteger
import kotlin.time.Clock

/**
 * Computes optional follow-up budget threshold warnings (>=80% or >=100%) after an expense is saved.
 */
internal object BudgetThresholdAlertChecker {

    suspend fun evaluate(
        context: Context,
        transactionRepository: TransactionRepository,
        transaction: Transaction,
        wallet: Wallet?,
        clock: Clock = Clock.System,
        zone: TimeZone = TimeZone.currentSystemDefault(),
    ): UiFeedback? {
        if (transaction.type != TransactionType.EXPENSE) return null
        val budgetCents = wallet?.budgetLimit?.amountInCents?.takeIf { it > 0L } ?: return null
        return try {
            val period = assetsPeriodAt(clock.now(), zone)
            val stats = transactionRepository
                .observeWalletStats(period.monthStartMillis, period.monthEndMillis)
                .first()
                .firstOrNull { it.walletId == wallet.id }
                ?: return null
            evaluatePercentage(
                context = context,
                walletName = wallet.name,
                spentCents = stats.currentMonthExpense.amountInCents,
                budgetCents = budgetCents,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private val hundred = BigInteger.valueOf(100L)
    private val eighty = BigInteger.valueOf(80L)

    internal fun evaluatePercentage(
        context: Context,
        walletName: String,
        spentCents: Long,
        budgetCents: Long,
    ): UiFeedback? {
        if (budgetCents <= 0L || spentCents <= 0L) return null
        val pct = BigInteger.valueOf(spentCents).multiply(hundred).divide(BigInteger.valueOf(budgetCents))
        return when {
            pct >= hundred -> UiFeedback(
                message = context.getString(R.string.budget_followup_exceeded_format, walletName, pct),
                type = FeedbackType.Warning,
                duration = FeedbackDuration.Long,
            )
            pct >= eighty -> UiFeedback(
                message = context.getString(R.string.budget_followup_warning_format, walletName, pct),
                type = FeedbackType.Warning,
                duration = FeedbackDuration.Long,
            )
            else -> null
        }
    }
}
