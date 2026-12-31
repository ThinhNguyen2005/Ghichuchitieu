package com.notepay.data.local

import com.notepay.data.local.entity.DebtEntity
import com.notepay.data.local.entity.DebtPaymentEntity
import com.notepay.data.local.entity.DebtWithPayments
import com.notepay.data.local.entity.WalletEntity
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.transform

/** Debt and linked child paths use the same scoped wallet and transaction graph. */
@Singleton
class ScopedDebtAccess @Inject constructor(
    private val database: NotePayDatabase,
    private val authority: LedgerAuthority,
) {
    private val dao get() = database.scopedLedgerDao()

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeAllWithPayments(): Flow<List<DebtWithPayments>> = authority.permit.flatMapLatest { current ->
        if (current == null) flowOf(emptyList()) else
            combine(dao.observeDebts(current.accountScope), dao.observePayments(current.accountScope)) { _, _ -> Unit }
                .transform {
                    if (authority.permit.value === current) {
                        val rows = authority.transact(current) {
                            dao.getDebts(current.accountScope).map { d ->
                                DebtWithPayments(d,dao.getDebtPayments(current.accountScope,d.id))
                            }
                        }
                        if (authority.permit.value === current) emit(rows)
                    }
                }
    }

    suspend fun <T> transact(block: suspend () -> T): T =
        authority.transact(checkNotNull(authority.permit.value) { "Ledger unavailable" }, block)

    private suspend fun scope() = authority.transactionPermit().accountScope

    suspend fun getById(id: Long): DebtEntity? = dao.getDebt(scope(),id)

    suspend fun getWithPaymentsById(id: Long): DebtWithPayments? =
        getById(id)?.let { DebtWithPayments(it,dao.getDebtPayments(scope(),id)) }

    suspend fun getPaymentsByDebtId(id: Long): List<DebtPaymentEntity> = dao.getDebtPayments(scope(),id)

    suspend fun getPaymentById(id: Long): DebtPaymentEntity? = dao.getDebtPayment(scope(),id)

    private suspend fun requireWritableWallet(id: Long): WalletEntity {
        val wallet = checkNotNull(dao.getWallet(scope(),id))
        if (wallet.scopeKey != "LOCAL" && wallet.sharedRole !in setOf("OWNER", "EDITOR")) {
            throw com.notepay.domain.shared.SharedWalletPermissionDeniedException("Shared wallet permission denied")
        }
        return wallet
    }

    private suspend fun debtScope(entity: DebtEntity): String =
        entity.walletId?.let { requireWritableWallet(it).scopeKey } ?: "LOCAL"

    suspend fun insertDebt(entity: DebtEntity): Long {
        require(entity.id==0L)
        return dao.insertDebt(entity.copy(scopeKey=debtScope(entity)))
    }

    suspend fun updateDebt(entity: DebtEntity) {
        val previous = checkNotNull(getById(entity.id))
        val owner = debtScope(entity)
        require(previous.scopeKey==owner)
        if (previous.walletId != entity.walletId || previous.type != entity.type) {
            require(getPaymentsByDebtId(entity.id).isEmpty()) { "Debt has payment history" }
        }
        check(dao.updateDebt(entity.copy(scopeKey=owner))==1)
    }

    suspend fun insertPayment(entity: DebtPaymentEntity): Long {
        require(entity.id==0L)
        val debt = checkNotNull(getById(entity.debtId))
        require(debtScope(debt)==debt.scopeKey)
        val paymentWallet = entity.walletId?.let { requireWritableWallet(it) }
        val debtCurrency = debt.walletId?.let { requireWritableWallet(it).currencyCode } ?: "VND"
        if (paymentWallet != null) {
            require(paymentWallet.scopeKey == debt.scopeKey && paymentWallet.currencyCode == debtCurrency) {
                "Payment wallet is incompatible with debt"
            }
        }
        entity.transactionId?.let { id ->
            validateLinkedPayment(debt, entity, paymentWallet, id)
            require(!dao.hasDebtPaymentLink(id) && !dao.hasAnyBillSplitLink(id)) {
                "Transaction has linked financial history"
            }
        }
        return dao.insertDebtPayment(entity.copy(scopeKey=debt.scopeKey))
    }

    private suspend fun validateLinkedPayment(
        debt: DebtEntity, payment: DebtPaymentEntity, wallet: WalletEntity?, transactionId: Long,
    ) {
        val tx = requireNotNull(dao.getTransaction(scope(), transactionId)) { "Linked transaction unavailable" }
        require(wallet != null && tx.scopeKey == debt.scopeKey && tx.walletId == wallet.id) {
            "Linked payment wallet mismatch"
        }
        val expectedType = when (debt.type) {
            "LEND" -> "INCOME"
            "BORROW" -> "EXPENSE"
            else -> throw IllegalArgumentException("Debt direction unavailable")
        }
        require(tx.type == expectedType && tx.amountCents == payment.amountCents && payment.amountCents > 0L) {
            "Linked payment amount or direction mismatch"
        }
        require(tx.deletedAtEpochMs == null && !tx.isInternalTransfer && tx.transferGroupId == null) {
            "Linked payment requires a live non-transfer transaction"
        }
    }

    suspend fun deletePaymentById(id: Long) {
        val payment = checkNotNull(getPaymentById(id))
        val debt = checkNotNull(getById(payment.debtId))
        require(debtScope(debt)==debt.scopeKey)
        // Never delete an unrelated or multiply-linked legacy transaction merely
        // because a payment contains its ID. An invalid graph is preserved.
        payment.transactionId?.let { transactionId ->
            if (database.billSplitDao().hasReconciliationForTransaction(transactionId)) {
                throw com.notepay.domain.model.ReconciledTransactionException()
            }
            val wallet = payment.walletId?.let { requireWritableWallet(it) }
            val currency = debt.walletId?.let { requireWritableWallet(it).currencyCode } ?: "VND"
            require(wallet?.currencyCode == currency) { "Payment wallet is incompatible with debt" }
            validateLinkedPayment(debt, payment, wallet, transactionId)
            require(dao.countDebtPaymentLinks(transactionId) == 1 && !dao.hasAnyBillSplitLink(transactionId)) {
                "Transaction has linked financial history"
            }
        }
        check(dao.deleteDebtPayment(id,debt.scopeKey)==1)
    }

    suspend fun deleteDebtById(id: Long) {
        val debt = checkNotNull(getById(id))
        require(debtScope(debt)==debt.scopeKey)
        check(dao.deleteEmptyDebt(id,debt.scopeKey)==1)
    }

    suspend fun getDebtsDueInRange(start: Long,end: Long): List<DebtEntity> =
        dao.getDebts(null).filter { !it.isSettled && it.dueDate?.let { date -> date in start..end }==true }

    suspend fun getTransaction(id: Long) = dao.getTransaction(scope(),id)
    suspend fun getWallet(id: Long) = dao.getWallet(scope(),id)

    suspend fun deleteLocalLinkedTransaction(id: Long) {
        val tx=checkNotNull(dao.getTransaction(null,id))
        require(!tx.isInternalTransfer && tx.transferGroupId==null)
        check(dao.deleteLocalTransaction(id)==1)
    }
}
