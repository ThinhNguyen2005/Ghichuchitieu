package com.notepay.data.repository

import android.content.Context
import androidx.room.withTransaction
import com.notepay.core.platform.widget.WidgetUpdateHelper
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.entity.DebtCreateReceiptEntity
import com.notepay.data.local.entity.DebtEntity
import com.notepay.data.local.entity.WalletEntity
import com.notepay.data.mapper.DebtMapper
import com.notepay.data.mapper.WalletMapper
import com.notepay.di.IoDispatcher
import com.notepay.domain.model.Debt
import com.notepay.domain.model.DebtCreationResult
import com.notepay.domain.model.DebtDraftConflictException
import com.notepay.domain.model.DebtPayment
import com.notepay.domain.model.DebtType
import com.notepay.domain.model.DebtWithHistory
import com.notepay.domain.model.TransactionType
import com.notepay.domain.repository.DebtRepository
import com.notepay.domain.shared.SharedTransactionSyncPort
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.security.MessageDigest
import javax.inject.Inject

class DebtRepositoryImpl @Inject constructor(
    private val database: NotePayDatabase,
    private val mapper: DebtMapper,
    private val walletMapper: WalletMapper,
    private val sharedTransactionSyncPort: SharedTransactionSyncPort,
    @param:ApplicationContext private val context: Context,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : DebtRepository {

    private val dao get() = database.debtDao()
    private val transactionDao get() = database.transactionDao()
    private val walletDao get() = database.walletDao()

    override fun observeAll(): Flow<List<DebtWithHistory>> =
        dao.observeAllWithPayments()
            .map { list -> list.map(mapper::toDomainWithHistory) }
            .flowOn(ioDispatcher)

    override fun observeByType(type: DebtType): Flow<List<DebtWithHistory>> =
        dao.observeByType(type.name)
            .map { list -> list.map(mapper::toDomainWithHistory) }
            .flowOn(ioDispatcher)

    override fun observeById(id: Long): Flow<DebtWithHistory?> =
        dao.observeWithPaymentsById(id)
            .map { it?.let(mapper::toDomainWithHistory) }
            .flowOn(ioDispatcher)

    override suspend fun getById(id: Long): DebtWithHistory? = withContext(ioDispatcher) {
        dao.getWithPaymentsById(id)?.let(mapper::toDomainWithHistory)
    }

    override suspend fun upsertDebt(debt: Debt): Long = withContext(ioDispatcher) {
        upsertDebtInTx(debt)
    }

    override suspend fun createDebtAtomically(
        debt: Debt,
        draftId: String,
        createLinkedTransaction: (suspend () -> Unit)?,
    ): DebtCreationResult = withContext(ioDispatcher) {
        require(draftId.isNotBlank() && debt.id == 0L && !debt.isSettled)
        val payloadHash = creationHash(draftId, debt, createLinkedTransaction != null)
        val result = database.withTransaction {
            val receipt = dao.getCreateReceipt(draftId)
            if (receipt != null) {
                if (receipt.payloadHash != payloadHash || receipt.debtId == null) throw DebtDraftConflictException()
                return@withTransaction DebtCreationResult(receipt.debtId, created = false)
            }
            if (createLinkedTransaction != null) {
                requireNonArchivedWallet(requireNotNull(debt.walletId))
                createLinkedTransaction()
            }
            val debtId = dao.insertDebt(mapper.toEntityDebt(debt))
            dao.insertCreateReceipt(DebtCreateReceiptEntity(draftId, debtId, payloadHash))
            DebtCreationResult(debtId, created = true)
        }
        if (result.created && createLinkedTransaction != null) notifyWidgetsSafely()
        result
    }

    // Preserve this field order across upgrades. Generated times and localized wallet notes can change on retry.
    private fun creationHash(draftId: String, debt: Debt, syncWithWallet: Boolean): String {
        val payload = JSONArray()
            .put(draftId)
            .put(debt.personName)
            .put(debt.phoneNumber)
            .put(debt.type.name)
            .put(debt.originalAmount.amountInCents)
            .put(debt.walletId)
            .put(debt.dueDate?.toEpochMilliseconds())
            .put(debt.note)
            .put(syncWithWallet)
        return MessageDigest.getInstance("SHA-256").digest(payload.toString().encodeToByteArray()).toHexString()
    }

    override suspend fun deleteDebt(id: Long) = withContext(ioDispatcher) {
        val outcome = database.withTransaction {
            var anyDeleted = false
            var anyShared = false
            val payments = dao.getPaymentsByDebtId(id)
            payments.forEach { payment ->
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
        database.withTransaction {
            validatePayment(payment)
            recordPaymentInTx(payment)
        }
    }

    override suspend fun recordPaymentAtomically(
        payment: DebtPayment,
        createLinkedTransaction: suspend () -> Long,
    ): Long = withContext(ioDispatcher) {
        val paymentId = database.withTransaction {
            requireNotNull(payment.walletId)
            val debt = validatePayment(payment)
            val expectedType = when (DebtType.valueOf(debt.type)) {
                DebtType.LEND -> TransactionType.INCOME
                DebtType.BORROW -> TransactionType.EXPENSE
            }
            val txId = createLinkedTransaction()
            require(transactionDao.getById(txId)?.type == expectedType.name) {
                "Linked payment transaction does not match the stored debt direction"
            }
            recordPaymentInTx(payment.copy(transactionId = txId))
        }
        notifyWidgetsSafely()
        paymentId
    }

    override suspend fun deletePayment(id: Long) = withContext(ioDispatcher) {
        val outcome = database.withTransaction {
            val payment = dao.getPaymentById(id) ?: return@withTransaction DeleteTxOutcome(
                deleted = false,
                shared = false,
            )
            val txOutcome = payment.transactionId?.let { txId ->
                deleteLinkedTransactionInTx(txId)
            } ?: DeleteTxOutcome(deleted = false, shared = false)
            dao.deletePaymentById(id)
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
        val debt = dao.getById(debtId) ?: return@withContext
        dao.updateDebt(debt.copy(isSettled = isSettled))
    }

    override suspend fun getDebtsDueInRange(startMillis: Long, endMillis: Long): List<Debt> =
        withContext(ioDispatcher) {
            dao.getDebtsDueInRange(startMillis, endMillis).map(mapper::toDomainDebt)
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

    // Called inside the same Room transaction as the wallet write and payment insert.
    private suspend fun validatePayment(payment: DebtPayment): DebtEntity {
        val debt = requireNotNull(dao.getById(payment.debtId))
        require(!debt.isSettled && payment.id == 0L)
        var remaining = debt.originalAmountCents
        for (row in dao.getPaymentsByDebtId(debt.id)) {
            require(row.amountCents in 1L..remaining)
            remaining -= row.amountCents
        }
        require(payment.amount.amountInCents in 1L..remaining)
        payment.walletId?.let { id ->
            val currency = debt.walletId?.let { requireNotNull(walletDao.getById(it)).currencyCode } ?: "VND"
            val target = requireNonArchivedWallet(id)
            require(target.currencyCode.equals(currency, ignoreCase = true))
        }
        return debt
    }

    private suspend fun requireNonArchivedWallet(id: Long): WalletEntity {
        require(id > 0L)
        val wallet = requireNotNull(walletDao.getById(id))
        require(!wallet.isArchived)
        return wallet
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
        val txEntity = transactionDao.getById(txId) ?: return DeleteTxOutcome(
            deleted = false,
            shared = false,
        )
        val walletEntity = walletDao.getById(txEntity.walletId)
        return if (walletEntity?.isShared == true) {
            sharedTransactionSyncPort.deleteSharedTransactionInTransaction(
                wallet = walletMapper.toDomain(walletEntity),
                txId = txId,
            )
            DeleteTxOutcome(deleted = true, shared = true)
        } else {
            transactionDao.delete(txId)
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
