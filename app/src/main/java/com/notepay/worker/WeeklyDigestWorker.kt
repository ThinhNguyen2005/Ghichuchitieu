package com.notepay.worker

import android.Manifest
import android.content.Context
import androidx.work.workDataOf
import com.notepay.data.local.DatabaseReadiness
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.notepay.R
import com.notepay.core.common.suspendRunCatching
import com.notepay.data.datastore.AppSettingsDataStore
import com.notepay.data.remote.CurrencyRateRepository
import com.notepay.domain.model.CurrencyConverter
import com.notepay.domain.model.Transaction
import com.notepay.domain.money.Money
import com.notepay.domain.model.TransactionType
import com.notepay.domain.repository.TransactionRepository
import com.notepay.domain.repository.WalletRepository
import com.notepay.core.platform.notification.NotificationHelper
import com.notepay.core.designsystem.formatter.MoneyFormatter
import com.notepay.core.designsystem.util.localizedName
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import java.math.BigDecimal
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

@HiltWorker
class WeeklyDigestWorker @AssistedInject constructor(
    @Assisted private val context: Context,
    @Assisted workerParams: WorkerParameters,
    private val appSettingsDataStore: AppSettingsDataStore,
    private val transactionRepository: TransactionRepository,
    private val walletRepository: WalletRepository,
    private val currencyRateRepository: CurrencyRateRepository,
    private val databaseReadiness: DatabaseReadiness,
) : CoroutineWorker(context, workerParams) {

    companion object {
        const val WORK_NAME = "weekly_financial_digest_work"
    }

    override suspend fun doWork(): Result {
        val enabled = appSettingsDataStore.weeklyDigestEnabled.first()
        if (!enabled) return Result.success()
        if (!databaseReadiness.ensureReady()) return Result.failure(workDataOf("reason" to "storage_unavailable"))

        val now = Clock.System.now()
        val sevenDaysAgo = now - 7.days
        val fourteenDaysAgo = now - 14.days

        val allTransactions = transactionRepository
            .observeByRange(fourteenDaysAgo.toEpochMilliseconds(), now.toEpochMilliseconds())
            .firstOrNull() ?: emptyList()
        val wallets = walletRepository.observeAll().firstOrNull().orEmpty()
        val walletCurrencyById = wallets.associate { it.id to it.currencyCode }
        val vndRates = suspendRunCatching { currencyRateRepository.getVndRatesOrFallback().rates }.getOrNull()

        val thisWeekExpenses = allTransactions.filter { tx ->
            !tx.isInternalTransfer && tx.type == TransactionType.EXPENSE && tx.occurredAt in sevenDaysAgo..now
        }
        val lastWeekExpenses = allTransactions.filter { tx ->
            !tx.isInternalTransfer && tx.type == TransactionType.EXPENSE && tx.occurredAt in fourteenDaysAgo..<sevenDaysAgo
        }

        val thisWeekCents = thisWeekExpenses.sumOf { amountVndCents(it, walletCurrencyById, vndRates) }
        val lastWeekCents = lastWeekExpenses.sumOf { amountVndCents(it, walletCurrencyById, vndRates) }

        if (thisWeekCents == 0L && thisWeekExpenses.isEmpty()) {
            return Result.success()
        }

        val totalExpenseThisWeek = Money(thisWeekCents)

        val comparisonText = if (lastWeekCents > 0L) {
            val diff = thisWeekCents - lastWeekCents
            val diffPercent = ((kotlin.math.abs(diff).toDouble() / lastWeekCents.toDouble()) * 100).toInt()
            if (diff > 0) {
                context.getString(R.string.notif_weekly_digest_comparison_increase, diffPercent)
            } else if (diff < 0) {
                context.getString(R.string.notif_weekly_digest_comparison_decrease, diffPercent)
            } else {
                context.getString(R.string.notif_weekly_digest_comparison_equal)
            }
        } else {
            ""
        }

        val topCategoryGroup = thisWeekExpenses
            .groupBy { it.category }
            .maxByOrNull { entry -> entry.value.sumOf { amountVndCents(it, walletCurrencyById, vndRates) } }

        val topCategoryText = if (topCategoryGroup != null) {
            val catTotal = Money(topCategoryGroup.value.sumOf { amountVndCents(it, walletCurrencyById, vndRates) })
            context.getString(
                R.string.notif_weekly_digest_top_category,
                topCategoryGroup.key.localizedName(context),
                MoneyFormatter.formatCompact(catTotal),
            )
        } else {
            ""
        }

        val canNotify = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (canNotify) {
            NotificationHelper.sendWeeklyDigest(
                context = context,
                totalSpentFormatted = MoneyFormatter.format(totalExpenseThisWeek),
                comparisonText = comparisonText,
                topCategoryText = topCategoryText,
            )
        }

        return Result.success()
    }

    private fun amountVndCents(
        tx: Transaction,
        walletCurrencyById: Map<Long, String>,
        vndRates: Map<String, BigDecimal>?,
    ): Long {
        val currency = walletCurrencyById[tx.walletId] ?: "VND"
        return CurrencyConverter.convertToVndCents(tx.amount.amountInCents, currency, vndRates)
    }
}
