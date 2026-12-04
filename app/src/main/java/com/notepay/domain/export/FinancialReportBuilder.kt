package com.notepay.domain.export

import com.notepay.domain.model.CurrencyConverter
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.model.Wallet
import com.notepay.domain.model.WalletPurpose
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

class FinancialReportBuilder {

    fun build(
        transactions: List<Transaction>,
        wallets: List<Wallet>,
        filter: FinancialReportFilter,
        zone: TimeZone = TimeZone.currentSystemDefault(),
        walletCurrencyById: Map<Long, String> = emptyMap(),
        vndRates: Map<String, BigDecimal>? = null,
    ): FinancialReportData {
        val walletMap = wallets.associateBy { it.id }
        val currencyById = walletCurrencyById.ifEmpty {
            wallets.associate { it.id to it.currencyCode }
        }

        val filtered = transactions
            .filter { tx -> !tx.isInternalTransfer }
            .filter { tx ->
                val date = tx.occurredAt.toLocalDateTime(zone).date
                date >= filter.startDate && date <= filter.endDate
            }
            .filter { tx ->
                filter.walletIds.isEmpty() || tx.walletId in filter.walletIds
            }
            .filter { tx ->
                when (filter.typeFilter) {
                    ExportTypeFilter.ALL -> true
                    ExportTypeFilter.INCOME -> tx.type == TransactionType.INCOME
                    ExportTypeFilter.EXPENSE -> tx.type == TransactionType.EXPENSE
                }
            }
            .sortedByDescending { it.occurredAt }

        val distinctCurrencies = filtered
            .map { resolveCurrency(it.walletId, currencyById, walletMap) }
            .distinct()
        val isMixedCurrency = distinctCurrencies.size > 1
        val summaryCurrency = if (distinctCurrencies.size == 1) distinctCurrencies.first() else "VND"

        val totalIncomeCents = filtered
            .filter { it.type == TransactionType.INCOME }
            .sumOf { summaryCentsOf(it, isMixedCurrency, currencyById, walletMap, vndRates) }
        val totalExpenseCents = filtered
            .filter { it.type == TransactionType.EXPENSE }
            .sumOf { summaryCentsOf(it, isMixedCurrency, currencyById, walletMap, vndRates) }

        val totalIncomeAmount = centsToDecimal(totalIncomeCents, summaryCurrency)
        val totalExpenseAmount = centsToDecimal(totalExpenseCents, summaryCurrency)
        val netProfitAmount = totalIncomeAmount.subtract(totalExpenseAmount)
        val totalIncomeMajor = totalIncomeCents / 100L
        val totalExpenseMajor = totalExpenseCents / 100L
        val netProfitMajor = totalIncomeMajor - totalExpenseMajor
        val ratio = if (totalExpenseCents > 0L) {
            totalIncomeCents.toDouble() / totalExpenseCents.toDouble()
        } else {
            null
        }

        val rows = filtered.map { tx ->
            val date = tx.occurredAt.toLocalDateTime(zone).date
            val wallet = walletMap[tx.walletId]
            val currencyCode = resolveCurrency(tx.walletId, currencyById, walletMap)
            ReportTransactionRow(
                dateIso = formatIsoDate(date),
                type = tx.type,
                categoryName = tx.category.displayName,
                walletName = wallet?.name.orEmpty(),
                amountMajor = tx.amount.toMajorUnitLong(),
                currencyCode = currencyCode,
                note = tx.note.trim(),
                amountDecimal = centsToDecimal(tx.amount.amountInCents, currencyCode),
            )
        }

        val walletBreakdowns = buildWalletBreakdowns(filtered, walletMap, currencyById)
        val categoryBreakdowns = buildCategoryBreakdowns(
            filtered = filtered,
            totalIncomeCents = totalIncomeCents,
            totalExpenseCents = totalExpenseCents,
            isMixedCurrency = isMixedCurrency,
            summaryCurrency = summaryCurrency,
            currencyById = currencyById,
            walletMap = walletMap,
            vndRates = vndRates,
        )

        return FinancialReportData(
            startDate = filter.startDate,
            endDate = filter.endDate,
            totalIncomeMajor = totalIncomeMajor,
            totalExpenseMajor = totalExpenseMajor,
            netProfitMajor = netProfitMajor,
            incomeExpenseRatio = ratio,
            walletBreakdowns = walletBreakdowns,
            rows = rows,
            categoryBreakdowns = categoryBreakdowns,
            summaryCurrencyCode = summaryCurrency,
            totalIncomeAmount = totalIncomeAmount,
            totalExpenseAmount = totalExpenseAmount,
            netProfitAmount = netProfitAmount,
        )
    }

    private fun buildWalletBreakdowns(
        filtered: List<Transaction>,
        walletMap: Map<Long, Wallet>,
        currencyById: Map<Long, String>,
    ): List<WalletReportBreakdown> = filtered
        .groupBy { it.walletId }
        .entries
        .sortedBy { (walletId, _) -> walletId }
        .map { (walletId, txs) ->
            val wallet = walletMap[walletId]
            val currencyCode = resolveCurrency(walletId, currencyById, walletMap)
            val incomeCents = txs.filter { it.type == TransactionType.INCOME }.sumOf { it.amount.amountInCents }
            val expenseCents = txs.filter { it.type == TransactionType.EXPENSE }.sumOf { it.amount.amountInCents }
            val incomeAmount = centsToDecimal(incomeCents, currencyCode)
            val expenseAmount = centsToDecimal(expenseCents, currencyCode)
            val incomeMajor = incomeCents / 100L
            val expenseMajor = expenseCents / 100L
            WalletReportBreakdown(
                walletId = walletId,
                walletName = wallet?.name ?: "#$walletId",
                purpose = wallet?.purpose ?: WalletPurpose.PERSONAL,
                currencyCode = currencyCode,
                totalIncomeMajor = incomeMajor,
                totalExpenseMajor = expenseMajor,
                netMajor = incomeMajor - expenseMajor,
                transactionCount = txs.size,
                totalIncomeAmount = incomeAmount,
                totalExpenseAmount = expenseAmount,
                netAmount = incomeAmount.subtract(expenseAmount),
            )
        }

    private fun buildCategoryBreakdowns(
        filtered: List<Transaction>,
        totalIncomeCents: Long,
        totalExpenseCents: Long,
        isMixedCurrency: Boolean,
        summaryCurrency: String,
        currencyById: Map<Long, String>,
        walletMap: Map<Long, Wallet>,
        vndRates: Map<String, BigDecimal>?,
    ): List<CategoryReportBreakdown> = filtered
        .groupBy { it.category.id to it.type }
        .entries
        .map { (_, txs) ->
            val sample = txs.first()
            val totalCents = txs.sumOf {
                summaryCentsOf(it, isMixedCurrency, currencyById, walletMap, vndRates)
            }
            val denominator = if (sample.type == TransactionType.INCOME) totalIncomeCents else totalExpenseCents
            val share = if (denominator > 0L) totalCents.toDouble() / denominator.toDouble() else 0.0
            val totalAmount = centsToDecimal(totalCents, summaryCurrency)
            CategoryReportBreakdown(
                categoryId = sample.category.id,
                categoryName = sample.category.displayName,
                type = sample.type,
                transactionCount = txs.size,
                totalMajor = totalCents / 100L,
                shareRatio = share,
                totalAmount = totalAmount,
            )
        }
        .sortedByDescending { it.totalAmount }

    private fun resolveCurrency(
        walletId: Long,
        currencyById: Map<Long, String>,
        walletMap: Map<Long, Wallet>,
    ): String = (currencyById[walletId] ?: walletMap[walletId]?.currencyCode ?: "VND")
        .uppercase(Locale.ROOT)

    private fun summaryCentsOf(
        tx: Transaction,
        isMixedCurrency: Boolean,
        currencyById: Map<Long, String>,
        walletMap: Map<Long, Wallet>,
        vndRates: Map<String, BigDecimal>?,
    ): Long {
        if (!isMixedCurrency) return tx.amount.amountInCents
        val currency = resolveCurrency(tx.walletId, currencyById, walletMap)
        return CurrencyConverter.convertToVndCents(tx.amount.amountInCents, currency, vndRates)
    }

    private fun centsToDecimal(cents: Long, currencyCode: String): BigDecimal {
        val scale = if (currencyCode.uppercase(Locale.ROOT) in CurrencyConverter.zeroDecimalCurrencies) 0 else 2
        return BigDecimal.valueOf(cents)
            .movePointLeft(2)
            .setScale(scale, RoundingMode.HALF_UP)
    }

    private fun formatIsoDate(date: LocalDate): String =
        String.format(Locale.ROOT, "%04d-%02d-%02d", date.year, date.month.number, date.day)
}
