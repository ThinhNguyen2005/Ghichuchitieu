package com.notepay.core.platform.notification

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.notepay.core.common.suspendRunCatching
import com.notepay.core.designsystem.formatter.MoneyFormatter
import com.notepay.data.datastore.AppSettingsDataStore
import com.notepay.data.datastore.BudgetSettingsStore
import com.notepay.data.remote.CurrencyRateRepository
import com.notepay.data.local.LocalWidgetLedger
import com.notepay.data.repository.TransactionRepositoryImpl
import com.notepay.domain.model.CurrencyConverter
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.money.Money
import com.notepay.domain.repository.TransactionRepository
import com.notepay.domain.repository.WalletRepository
import com.notepay.domain.usecase.GetMonthlySummaryUseCase
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import java.math.BigInteger
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock

@Singleton
class BudgetAlertNotifier internal constructor(
    private val appSettingsDataStore: AppSettingsDataStore,
    private val budgetSettingsStore: BudgetSettingsStore,
    private val walletRepository: WalletRepository,
    private val getMonthlySummaryUseCase: GetMonthlySummaryUseCase,
    private val context: Context,
    private val transactionRepository: TransactionRepository? = null,
    private val currencyRateRepository: CurrencyRateRepository? = null,
    private val clock: Clock = Clock.System,
    private val timeZone: TimeZone = TimeZone.currentSystemDefault(),
    private val localLedger: LocalWidgetLedger? = null,
) {
    @Inject
    constructor(
        appSettingsDataStore: AppSettingsDataStore,
        budgetSettingsStore: BudgetSettingsStore,
        walletRepository: WalletRepository,
        getMonthlySummaryUseCase: GetMonthlySummaryUseCase,
        @ApplicationContext context: Context,
        transactionRepository: TransactionRepository,
        currencyRateRepository: CurrencyRateRepository,
        localLedger: LocalWidgetLedger,
    ) : this(
        appSettingsDataStore,
        budgetSettingsStore,
        walletRepository,
        getMonthlySummaryUseCase,
        context,
        transactionRepository,
        currencyRateRepository,
        Clock.System,
        TimeZone.currentSystemDefault(),
        localLedger,
    )

    suspend fun checkAndNotify(walletId: Long? = null) {
        val enabled = appSettingsDataStore.budgetAlertsEnabled.firstOrNull() ?: false
        if (!enabled) return

        val now = clock.now().toLocalDateTime(timeZone)
        val year = now.year
        val month = now.month.number
        val monthKey = "%d-%02d".format(Locale.US, year, month)

        val permit=localLedger?.currentPermit()
        if (localLedger!=null && permit==null) return
        val (start,end)=TransactionRepositoryImpl.monthRange(year,month)
        val local=if (permit!=null) localLedger?.read(permit,start,end) else null
        val activeWallet = if (local!=null) {
            if (walletId!=null) local.wallets.firstOrNull { it.id==walletId } ?: return
            else local.wallets.firstOrNull { it.isActive } ?: local.wallets.firstOrNull()
        } else if (walletId != null) {
            walletRepository.getById(walletId)
        } else {
            walletRepository.observeActive().firstOrNull()
                ?: walletRepository.observeAll().firstOrNull()?.firstOrNull()
        }

        val walletBudget = activeWallet?.budgetLimit?.takeIf { it.amountInCents > 0L }
        val globalBudgetCents = budgetSettingsStore.settings.firstOrNull()?.monthlyBudgetCents ?: 0L
        val globalBudget = if (globalBudgetCents > 0L) Money(globalBudgetCents) else null

        val scopedWalletId = if (walletBudget != null) activeWallet?.id else null
        val effectiveBudget = walletBudget ?: globalBudget ?: return

        val scopeKey = receiptScope(permit?.epoch, scopedWalletId)
        val lastNotifiedThreshold = appSettingsDataStore.getBudgetAlertThreshold(scopeKey, monthKey)

        val totalExpense = if (local != null) {
            resolveLocalMonthlyExpense(local, year, month, scopedWalletId)
        } else {
            resolveMonthlyExpense(year, month, scopedWalletId)
        }

        val spentCents = totalExpense.amountInCents
        val limitCents = effectiveBudget.amountInCents
        if (spentCents <= 0L) return
        // The overspent title does not display percent; cap only its unused
        // presentation integer, after exact threshold comparison arithmetic.
        val percent = BigInteger.valueOf(spentCents).multiply(BigInteger.valueOf(100L))
            .divide(BigInteger.valueOf(limitCents))
            .min(BigInteger.valueOf(Int.MAX_VALUE.toLong())).toInt()

        val canNotify = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (!canNotify || localLedger!=null && localLedger.currentPermit()!==permit) return

        notifyThreshold(scopeKey, monthKey, lastNotifiedThreshold, totalExpense, effectiveBudget, percent) {
            localLedger == null || localLedger.currentPermit() === permit
        }
    }

    // Numeric wallet IDs may be reused by restore. The durable epoch is stable
    // across restart/re-auth, but changes when restore commits. Unstamped
    // historical thresholds have no proven ledger origin.
    private fun receiptScope(epoch: String?, walletId: Long?): String {
        val budgetScope = if (walletId != null) "$SCOPE_WALLET_PREFIX$walletId" else SCOPE_GLOBAL
        return epoch?.let { "ledger:$it:$budgetScope" } ?: budgetScope
    }

    private suspend fun notifyThreshold(
        scopeKey: String,
        monthKey: String,
        lastNotifiedThreshold: Int,
        totalExpense: Money,
        effectiveBudget: Money,
        percent: Int,
        isCurrent: () -> Boolean,
    ) {
        val threshold = when {
            percent >= THRESHOLD_EXCEEDED && lastNotifiedThreshold < THRESHOLD_EXCEEDED -> THRESHOLD_EXCEEDED
            percent >= THRESHOLD_WARNING && lastNotifiedThreshold < THRESHOLD_WARNING -> THRESHOLD_WARNING
            else -> return
        }
        if (!isCurrent()) return
        val delivered = NotificationHelper.sendBudgetAlert(
            context = context,
            isOverspent = threshold == THRESHOLD_EXCEEDED,
            spentFormatted = MoneyFormatter.format(totalExpense),
            limitFormatted = MoneyFormatter.format(effectiveBudget),
            percentage = percent,
        )
        // A denied or revoked permission must not consume the threshold.
        if (delivered && isCurrent()) appSettingsDataStore.recordBudgetAlertNotification(scopeKey, monthKey, threshold)
    }

    private suspend fun resolveLocalMonthlyExpense(
        snapshot: LocalWidgetLedger.Snapshot,
        year: Int,
        month: Int,
        walletIdForScopedBudget: Long?,
    ): Money {
        if (walletIdForScopedBudget != null) {
            return GetMonthlySummaryUseCase.summarize(
                year, month, snapshot.transactions.filter { it.walletId == walletIdForScopedBudget },
            ).totalExpense
        }
        val activeWallets = snapshot.wallets.filterNot { it.isArchived }
        val currencies = activeWallets.associate { it.id to it.currencyCode }
        val rates = currencyRateRepository?.let { repo ->
            suspendRunCatching { repo.getVndRatesOrFallback().rates }.getOrNull()
        }
        return Money(snapshot.transactions
            .filter { tx -> isIncludedGlobalExpense(tx, true, currencies.keys) }
            .sumOf { tx ->
                CurrencyConverter.convertToVndCents(tx.amount.amountInCents, currencies.getValue(tx.walletId), rates)
            })
    }

    private suspend fun resolveMonthlyExpense(
        year: Int,
        month: Int,
        walletIdForScopedBudget: Long?,
    ): Money {
        if (walletIdForScopedBudget != null) {
            return getMonthlySummaryUseCase(year, month, walletIdForScopedBudget)
                .firstOrNull()?.totalExpense ?: Money.ZERO
        }
        val txRepo = transactionRepository
            ?: return getMonthlySummaryUseCase(year, month, null).firstOrNull()?.totalExpense ?: Money.ZERO
        return resolveGlobalMonthlyExpense(year, month, txRepo)
    }

    private suspend fun resolveGlobalMonthlyExpense(
        year: Int,
        month: Int,
        txRepo: TransactionRepository,
    ): Money {
        val allWallets = walletRepository.observeAll().firstOrNull().orEmpty()
        val activeWallets = allWallets.filterNot { it.isArchived }
        val activeWalletIds = activeWallets.map { it.id }.toSet()
        val walletCurrencyById = activeWallets.associate { it.id to it.currencyCode }
        val rates = currencyRateRepository?.let { repo ->
            suspendRunCatching { repo.getVndRatesOrFallback().rates }.getOrNull()
        }
        val transactions = txRepo.observeByMonth(year, month).firstOrNull().orEmpty()
        val totalVndCents = transactions
            .asSequence()
            .filter { tx -> isIncludedGlobalExpense(tx, allWallets.isNotEmpty(), activeWalletIds) }
            .sumOf { tx ->
                val walletCurrency = walletCurrencyById[tx.walletId] ?: DEFAULT_CURRENCY
                CurrencyConverter.convertToVndCents(tx.amount.amountInCents, walletCurrency, rates)
            }
        return Money(totalVndCents)
    }

    private fun isIncludedGlobalExpense(
        tx: Transaction,
        hasWalletCatalog: Boolean,
        activeWalletIds: Set<Long>,
    ): Boolean {
        if (tx.isInternalTransfer || tx.type != TransactionType.EXPENSE) return false
        return !hasWalletCatalog || tx.walletId in activeWalletIds
    }

    companion object {
        internal const val SCOPE_GLOBAL = "global"
        internal const val SCOPE_WALLET_PREFIX = "wallet_"
        private const val DEFAULT_CURRENCY = "VND"
        private const val THRESHOLD_WARNING = 80
        private const val THRESHOLD_EXCEEDED = 100
    }
}
