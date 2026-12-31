package com.notepay.data.repository

import android.content.Context
import com.notepay.core.platform.widget.WidgetUpdateHelper
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.ScopedDebtAccess
import com.notepay.data.mapper.DebtMapper
import com.notepay.data.mapper.WalletMapper
import com.notepay.di.IoDispatcher
import com.notepay.domain.model.Debt
import com.notepay.domain.model.DebtPayment
import com.notepay.domain.model.DebtType
import com.notepay.domain.model.DebtWithHistory
import com.notepay.domain.repository.DebtRepository
import com.notepay.domain.shared.SharedTransactionSyncPort
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import javax.inject.Inject

class DebtRepositoryImpl @Inject constructor(
    private val database: NotePayDatabase,
    private val dao: ScopedDebtAccess,
    private val mapper: DebtMapper,
    private val walletMapper: WalletMapper,
    private val sharedTransactionSyncPort: SharedTransactionSyncPort,
    @param:ApplicationContext private val context: Context,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : DebtRepository {

    override fun observeAll(): Flow<List<DebtWithHistory>> =
        dao.observeAllWithPayments()
            .map { list -> list.map(mapper::toDomainWithHistory) }
            .flowOn(ioDispatcher)

    override fun observeRecovery(): Flow<List<com.notepay.domain.model.DebtRecoveryRecord>> =
        dao.observeRecovery().flowOn(ioDispatcher)

    override fun observeLocalReviewMetadata(): Flow<com.notepay.domain.model.LocalDebtReviewMetadata?> =
        dao.observeLocalReviewMetadata().flowOn(ioDispatcher)

    override fun observeByType(type: DebtType): Flow<List<DebtWithHistory>> =
        dao.observeAllWithPayments().map { rows -> rows.filter { it.debt.type == type.name } }
            .map { list -> list.map(mapper::toDomainWithHistory) }
            .flowOn(ioDispatcher)

    override fun observeById(id: Long): Flow<DebtWithHistory?> =
        dao.observeAllWithPayments().map { rows -> rows.firstOrNull { it.debt.id == id } }
            .map { it?.let(mapper::toDomainWithHistory) }
            .flowOn(ioDispatcher)

    override suspend fun getById(id: Long): DebtWithHistory? = withContext(ioDispatcher) {
        dao.transact { dao.getWithPaymentsById(id)?.let(mapper::toDomainWithHistory) }
    }

    override suspend fun upsertDebt(debt: Debt): Long = withContext(ioDispatcher) {
        dao.transact { upsertDebtInTx(debt) }
    }

    override suspend fun createDebtAtomically(
        debt: Debt,
        beforeCommit: suspend () -> Unit,
    ): Long = withContext(ioDispatcher) {
        dao.transact {
            dao.preflightDebt(mapper.toEntityDebt(debt))
            beforeCommit()
            upsertDebtInTx(debt)
        }
    }

    override suspend fun deleteDebt(id: Long) = withContext(ioDispatcher) {
        val outcome = dao.transact {
            dao.requireMutationDebt(id)
            var anyDeleted = false
            var anyShared = false
            val payments = dao.getPaymentsByDebtId(id)
            payments.forEach { payment ->
                dao.deletePaymentById(payment.id)
                payment.transactionId?.let { txId ->
                    val txOutcome = deleteLinkedTransactionInTx(txId)
                    anyDeleted = anyDeleted || txOutcome.deleted
                    anyShared = anyShared || txOutcome.shared
                }
            }
            dao.deleteDebtById(id)
            DeleteTxOutcome(deleted = anyDeleted, shared = anyShared)
        }
        afterLinkedTransactionDeleted(outcome)
    }

    override suspend fun recordPayment(payment: DebtPayment): Long = withContext(ioDispatcher) {
        dao.transact {
            recordPaymentInTx(payment)
        }
    }

    override suspend fun recordPaymentAtomically(
        payment: DebtPayment,
        createLinkedTransaction: suspend () -> Long,
    ): Long = withContext(ioDispatcher) {
        dao.transact {
            dao.preflightPayment(mapper.toEntityPayment(payment))
            val txId = createLinkedTransaction()
            recordPaymentInTx(payment.copy(transactionId = txId))
        }
    }

    override suspend fun deletePayment(id: Long) = withContext(ioDispatcher) {
        val outcome = dao.transact {
            val payment = dao.requireMutationPayment(id)
            dao.deletePaymentById(id)
            val txOutcome = payment.transactionId?.let { txId ->
                deleteLinkedTransactionInTx(txId)
            } ?: DeleteTxOutcome(deleted = false, shared = false)
            val debtWithPayments = dao.getWithPaymentsById(payment.debtId)
            if (debtWithPayments != null) {
                val totalPaidCents = debtWithPayments.payments.sumOf { it.amountCents }
                val originalCents = debtWithPayments.debt.originalAmountCents
                if (totalPaidCents < originalCents && debtWithPayments.debt.isSettled) {
                    dao.updateDebt(debtWithPayments.debt.copy(isSettled = false))
                }
            }
            txOutcome
        }
        afterLinkedTransactionDeleted(outcome)
    }

    override suspend fun markSettled(debtId: Long, isSettled: Boolean) = withContext(ioDispatcher) {
        dao.transact {
            val debt = dao.requireMutationDebt(debtId)
            dao.updateDebt(debt.copy(isSettled = isSettled))
        }
    }

    override suspend fun getDebtsDueInRange(startMillis: Long, endMillis: Long): List<Debt> =
        withContext(ioDispatcher) {
            dao.transact { dao.getDebtsDueInRange(startMillis, endMillis).map(mapper::toDomainDebt) }
        }

    private suspend fun upsertDebtInTx(debt: Debt): Long {
        val entity = mapper.toEntityDebt(debt)
        return if (entity.id == 0L) {
            dao.insertDebt(entity)
        } else {
            dao.updateDebt(entity)
            entity.id
        }
    }

    private suspend fun recordPaymentInTx(payment: DebtPayment): Long {
        val entity = mapper.toEntityPayment(payment)
        val paymentId = dao.insertPayment(entity)
        val debtWithPayments = dao.getWithPaymentsById(payment.debtId)
        if (debtWithPayments != null) {
            val totalPaidCents = debtWithPayments.payments.sumOf { it.amountCents }
            val originalCents = debtWithPayments.debt.originalAmountCents
            if (totalPaidCents >= originalCents && !debtWithPayments.debt.isSettled) {
                dao.updateDebt(debtWithPayments.debt.copy(isSettled = true))
            }
        }
        return paymentId
    }

    private suspend fun deleteLinkedTransactionInTx(txId: Long): DeleteTxOutcome {
        if (database.billSplitDao().hasReconciliationForTransaction(txId)) {
            throw com.notepay.domain.model.ReconciledTransactionException()
        }
        val txEntity = checkNotNull(dao.getTransaction(txId)) { "Linked transaction unavailable" }
        val walletEntity = dao.getWallet(txEntity.walletId)
        return if (walletEntity?.isShared == true) {
            sharedTransactionSyncPort.deleteSharedTransactionInTransaction(
                wallet = walletMapper.toDomain(walletEntity),
                txId = txId,
            )
            DeleteTxOutcome(deleted = true, shared = true)
        } else {
            dao.deleteLocalLinkedTransaction(txId)
            DeleteTxOutcome(deleted = true, shared = false)
        }
    }

    private fun afterLinkedTransactionDeleted(outcome: DeleteTxOutcome) {
        if (outcome.shared) {
            sharedTransactionSyncPort.scheduleSync()
        }
        if (outcome.deleted) {
            notifyWidgetsSafely()
        }
    }

    private fun notifyWidgetsSafely() {
        try {
            WidgetUpdateHelper.notifyWidgetsDataChanged(context)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Database commit succeeded; widget refresh failure must not fail the caller.
        }
    }

    private data class DeleteTxOutcome(
        val deleted: Boolean,
        val shared: Boolean,
    )
}
