package com.notepay.data.local

import com.notepay.data.local.entity.BillSplitCreateReceiptEntity
import com.notepay.data.local.entity.BillSplitEntity
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transform

/** Bill splits currently use a verified local parent; mixed collaboration semantics must not be inferred. */
@Singleton
class ScopedBillSplitAccess @Inject constructor(
    private val database: NotePayDatabase,
    private val authority: LedgerAuthority,
) {
    private val dao get() = database.scopedLedgerDao()

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeAll(): Flow<List<BillSplitEntity>> = authority.permit.flatMapLatest { permit ->
        if (permit == null) flowOf(emptyList()) else dao.observeLocalSplits().transform { rows ->
            if (authority.permit.value === permit) emit(rows)
        }
    }

    fun observeByTransaction(id: Long) = observeAll().map { rows -> rows.filter { it.transactionId == id } }
    fun observeUnpaid() = observeAll().map { rows -> rows.filterNot { it.isPaid } }
    fun observePaid() = observeAll().map { rows -> rows.filter { it.isPaid }.sortedByDescending { it.paidAt } }

    suspend fun <T> transact(block: suspend () -> T): T =
        authority.transact(checkNotNull(authority.permit.value) { "Ledger unavailable" }, block)

    suspend fun getById(id: Long): BillSplitEntity? = dao.getLocalSplit(id)
    suspend fun getByMemoCode(memo: String): BillSplitEntity? = dao.getLocalSplitByMemo(memo).singleOrNull()

    private suspend fun localExpense(id: Long) = checkNotNull(dao.getTransaction(null,id)).also {
        require(it.type=="EXPENSE" && !it.isInternalTransfer && it.transferGroupId==null)
        require(!dao.hasDebtPaymentLink(id)) { "Transaction has linked financial history" }
    }

    suspend fun upsert(entity: BillSplitEntity): Long {
        localExpense(entity.transactionId)
        val local=entity.copy(scopeKey="LOCAL")
        if (entity.id==0L) {
            require(entity.reconciliationTxId==null)
            return dao.insertSplit(local)
        }
        val previous=checkNotNull(getById(entity.id))
        require(previous.reconciliationTxId==null && entity.reconciliationTxId==null)
        check(dao.updateSplit(local)==1)
        return entity.id
    }

    suspend fun getCreateReceipt(request: String) = dao.getLocalSplitReceipt(request)
    suspend fun insertCreateReceipt(receipt: BillSplitCreateReceiptEntity) {
        localExpense(receipt.transactionId)
        dao.insertSplitReceipt(receipt)
    }
    suspend fun insertAll(rows: List<BillSplitEntity>) {
        rows.forEach { require(it.id==0L); upsert(it) }
    }

    suspend fun delete(id: Long) {
        checkNotNull(getById(id))
        check(dao.deleteLocalSplit(id)==1)
    }

    suspend fun markAsPaid(id: Long, paidAt: Long): Int {
        val split = getById(id) ?: return 0
        require(!dao.hasDebtPaymentLink(split.transactionId)) { "Transaction has linked financial history" }
        return dao.markLocalSplitPaid(id,paidAt)
    }

    suspend fun markAsPaidWithReconciliation(id: Long, paidAt: Long, incomeId: Long): Int {
        val split = checkNotNull(getById(id))
        require(!dao.hasDebtPaymentLink(split.transactionId)) { "Transaction has linked financial history" }
        val income=checkNotNull(dao.getTransaction(null,incomeId))
        require(income.type=="INCOME" && !income.isInternalTransfer && income.transferGroupId==null)
        require(!dao.hasDebtPaymentLink(incomeId)) { "Transaction has linked financial history" }
        return dao.markLocalSplitReconciled(id,paidAt,incomeId)
    }

    /** Global integrity blocker only; never expose another owner's linked history. */
    suspend fun isIncomeAlreadyUsed(id: Long): Boolean =
        database.billSplitDao().countByReconciliationTxId(id) > 0 || dao.hasDebtPaymentLink(id)
}
