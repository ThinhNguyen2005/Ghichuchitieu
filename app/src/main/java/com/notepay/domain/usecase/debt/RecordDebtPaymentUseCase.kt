package com.notepay.domain.usecase.debt

import com.notepay.di.IoDispatcher
import com.notepay.domain.model.Category
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.model.Debt
import com.notepay.domain.model.DebtPayment
import com.notepay.domain.model.DebtType
import com.notepay.domain.repository.DebtRepository
import com.notepay.domain.usecase.AddTransactionUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import javax.inject.Inject

class RecordDebtPaymentUseCase @Inject constructor(
    private val debtRepository: DebtRepository,
    private val addTransactionUseCase: AddTransactionUseCase,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    /**
     * @param transactionNote ghi chú cho giao dịch ví, do tầng hiển thị dịch sẵn vì domain
     * không giữ chuỗi hiển thị. Chỉ dùng khi [syncWithWallet] bật.
     */
    suspend operator fun invoke(
        debt: Debt,
        payment: DebtPayment,
        syncWithWallet: Boolean = false,
        transactionNote: String = "",
    ): Result<Long> = try {
        withContext(ioDispatcher) {
            require(payment.debtId == debt.id)
            val walletId = if (syncWithWallet) requireNotNull(payment.walletId).also { require(it > 0L) } else null
            if (walletId != null) {
                val isLend = debt.type == DebtType.LEND
                val txType = if (isLend) TransactionType.INCOME else TransactionType.EXPENSE
                val category = if (isLend) Category.INCOME_OTHER else Category.BILL

                val transaction = Transaction(
                    id = 0L,
                    amount = payment.amount,
                    type = txType,
                    category = category,
                    note = transactionNote,
                    occurredAt = payment.paidAt,
                    walletId = walletId,
                    createdAt = Clock.System.now(),
                )
                val paymentId = debtRepository.recordPaymentAtomically(payment) {
                    addTransactionUseCase.invokeInTransaction(transaction, deferWidgetRefresh = true)
                }
                addTransactionUseCase.afterTransactionCommitted(transaction)
                Result.success(paymentId)
            } else {
                Result.success(debtRepository.recordPayment(payment))
            }
        }
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (error: Throwable) {
        Result.failure(error)
    }
}
