package com.notepay.service

import com.notepay.R
import com.notepay.core.common.util.StringUtils
import com.notepay.data.local.LedgerAuthority
import com.notepay.domain.model.BillSplit
import com.notepay.domain.model.Category
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionNotePolicy
import com.notepay.domain.model.TransactionType
import com.notepay.domain.model.Wallet
import com.notepay.domain.notification.ParsedNotification
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import java.util.Locale

/** Financial reconciliation and expense follow-ups retain the listener's admitted ledger origin. */
internal suspend fun NotePayNotificationListenerService.tryHandleDebtRepayment(
    origin: LedgerAuthority.Permit,
    parsed: ParsedNotification,
    textToParse: String?,
    walletToUse: Wallet,
    packageName: String,
    currentTime: Long,
): Boolean {
    if (parsed.type != TransactionType.INCOME) return false
    val unpaidSplits = billSplitRepository.observeUnpaid().firstOrNull() ?: emptyList()
    if (unpaidSplits.isEmpty()) return false
    val cleanText = StringUtils.removeVietnameseAccents(textToParse.orEmpty()).uppercase(Locale.ROOT)

    // 1. Khớp mã đối soát đơn lẻ (Case 3)
    val matchingSplit = unpaidSplits.find { split ->
        val cleanSplitMemo = StringUtils.removeVietnameseAccents(split.memoCode).uppercase(Locale.ROOT)
        cleanSplitMemo.isNotBlank() && cleanText.contains(cleanSplitMemo)
    }
    if (matchingSplit != null) {
        return handleSingleDebtRepayment(origin, matchingSplit, parsed, walletToUse, packageName, currentTime)
    }

    // 2. Khớp mã đối soát gộp: NP <TÊN_NGƯỜI_NỢ> (Case 4)
    val matchedBulk = unpaidSplits
        .map { it.debtorName }
        .distinct()
        .firstNotNullOfOrNull { debtor ->
            val sanitized = debtor.filter { it.isLetterOrDigit() || it.isWhitespace() }.trim().uppercase(Locale.ROOT)
            val cleanMemo = StringUtils.removeVietnameseAccents("NP $sanitized").uppercase(Locale.ROOT)
            if (sanitized.isNotEmpty() && cleanText.contains(cleanMemo)) debtor to cleanMemo else null
        } ?: return false

    return handleBulkDebtRepayment(
        origin, matchedBulk.first, matchedBulk.second, unpaidSplits, parsed, walletToUse, packageName, currentTime,
    )
}

private suspend fun NotePayNotificationListenerService.handleSingleDebtRepayment(
    origin: LedgerAuthority.Permit,
    matchingSplit: BillSplit,
    parsed: ParsedNotification,
    walletToUse: Wallet,
    packageName: String,
    currentTime: Long,
): Boolean {
    if (parsed.amount.amountInCents < matchingSplit.amount.amountInCents) return false
    debugLog("Matched single debt repayment")
    val note = TransactionNotePolicy.truncate(
        getString(R.string.notif_debt_repayment_note, matchingSplit.debtorName, matchingSplit.memoCode),
    )
    persistDebtRepayment(
        origin, listOf(matchingSplit.id), matchingSplit.transactionId, note, parsed, walletToUse, packageName, currentTime,
    ) ?: return true

    val currentUnpaidSplits = billSplitRepository.observeUnpaid().firstOrNull() ?: emptyList()
    val debtorRemainingDebt = currentUnpaidSplits
        .filter { it.debtorName == matchingSplit.debtorName }
        .sumOf { it.amount.amountInCents }

    showDebtRepaymentSingleNotification(
        origin, matchingSplit.debtorName, parsed.amount.amountInCents, debtorRemainingDebt, walletToUse.name,
    )
    return true
}

private suspend fun NotePayNotificationListenerService.handleBulkDebtRepayment(
    origin: LedgerAuthority.Permit,
    matchedDebtor: String,
    bulkMemoCode: String,
    unpaidSplits: List<BillSplit>,
    parsed: ParsedNotification,
    walletToUse: Wallet,
    packageName: String,
    currentTime: Long,
): Boolean {
    val debtorSplits = unpaidSplits.filter { it.debtorName == matchedDebtor }
    val expectedTotalCents = debtorSplits.sumOf { it.amount.amountInCents }
    if (debtorSplits.isEmpty() || parsed.amount.amountInCents < expectedTotalCents) return false
    debugLog("Matched bulk debt repayment")
    val note = TransactionNotePolicy.truncate(
        getString(R.string.notif_debt_repayment_bulk_note, matchedDebtor, debtorSplits.size, bulkMemoCode),
    )
    persistDebtRepayment(
        origin, debtorSplits.map { it.id }, debtorSplits.first().transactionId, note, parsed, walletToUse, packageName, currentTime,
    ) ?: return true

    showDebtRepaymentBulkNotification(origin, matchedDebtor, parsed.amount.amountInCents, debtorSplits.size, walletToUse.name)
    return true
}

private suspend fun NotePayNotificationListenerService.persistDebtRepayment(
    origin: LedgerAuthority.Permit,
    splitIds: List<Long>,
    parentTransactionId: Long,
    note: String,
    parsed: ParsedNotification,
    walletToUse: Wallet,
    packageName: String,
    currentTime: Long,
): Long? {
    val parentTx = transactionRepository.getById(parentTransactionId)
    val now = Clock.System.now()
    val refundTx = Transaction(
        id = 0L,
        amount = parsed.amount,
        type = TransactionType.INCOME,
        category = parentTx?.category ?: Category.DEFAULT_INCOME,
        note = note,
        occurredAt = now,
        walletId = walletToUse.id,
        isAutoCapture = true,
    )
    val savedTxId = try {
        billSplitRepository.markSplitsPaidAtomically(splitIds, now) {
            addTransaction.invokeInTransaction(refundTx)
        }
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: Exception) {
        debugLog("Failed to record debt repayment")
        showErrorNotification(getString(R.string.error_record_debt_payment), getString(R.string.error_sqlite_domain), origin)
        return null
    } ?: return null

    addTransaction.scheduleSharedSyncIfNeeded(walletToUse)
    if (savedTxId > 0L) {
        rememberPendingTransfer(
            NotePayNotificationListenerService.PendingTransfer(
                parsed.amount.amountInCents, parsed.type, currentTime, savedTxId, packageName, walletToUse.id, origin,
            ),
        )
    }
    return savedTxId
}

internal suspend fun NotePayNotificationListenerService.checkBudgetAlert(origin: LedgerAuthority.Permit) {
    if (monthlyBudgetCents <= 0L) return

    val zone = TimeZone.currentSystemDefault()
    val now = Clock.System.now().toLocalDateTime(zone)
    val transactions = transactionRepository.observeByMonth(now.year, now.month.number).firstOrNull() ?: emptyList()

    val totalSpentCents = transactions
        .filter { it.type == TransactionType.EXPENSE && !it.isInternalTransfer }
        .sumOf { it.amount.amountInCents }

    if (totalSpentCents >= monthlyBudgetCents) {
        val percentUsed = (totalSpentCents * 100 / monthlyBudgetCents).toInt()
        showBudgetAlertNotification(
            origin = origin,
            spentCents = totalSpentCents,
            budgetCents = monthlyBudgetCents,
            percentUsed = percentUsed,
            isLimitExceeded = true
        )
    } else if (totalSpentCents >= (monthlyBudgetCents * 80 / 100)) {
        val percentUsed = (totalSpentCents * 100 / monthlyBudgetCents).toInt()
        showBudgetAlertNotification(
            origin = origin,
            spentCents = totalSpentCents,
            budgetCents = monthlyBudgetCents,
            percentUsed = percentUsed,
            isLimitExceeded = false
        )
    }
}

internal suspend fun NotePayNotificationListenerService.checkSubscriptionDetection(origin: LedgerAuthority.Permit, transaction: Transaction) {
    val subscriptions = subscriptionRepository.observeAll().firstOrNull() ?: emptyList()

    val isAlreadySubscribed = subscriptions.any {
        it.name.contains(transaction.note, ignoreCase = true) ||
        transaction.note.contains(it.name, ignoreCase = true)
    }
    if (isAlreadySubscribed) return

    val now = Clock.System.now()
    val fromInstant = now - 32.days
    val toInstant = now - 28.days

    val similarTxList = transactionRepository.findRecentSimilar(
        noteKeyword = transaction.note,
        fromMillis = fromInstant.toEpochMilliseconds(),
        toMillis = toInstant.toEpochMilliseconds()
    )

    val similarTx = similarTxList.firstOrNull {
        val diff = kotlin.math.abs(it.amount.amountInCents - transaction.amount.amountInCents)
        diff <= (transaction.amount.amountInCents * 10 / 100)
    }

    if (similarTx != null) {
        showSubscriptionDetectedNotification(
            origin = origin,
            name = transaction.note,
            amountCents = transaction.amount.amountInCents
        )
    }
}
