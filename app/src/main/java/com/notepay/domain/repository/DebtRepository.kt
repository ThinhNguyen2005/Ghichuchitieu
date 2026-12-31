package com.notepay.domain.repository

import com.notepay.domain.model.Debt
import com.notepay.domain.model.DebtCreationResult
import com.notepay.domain.model.DebtPayment
import com.notepay.domain.model.DebtType
import com.notepay.domain.model.DebtWithHistory
import kotlinx.coroutines.flow.Flow

interface DebtRepository {
    fun observeAll(): Flow<List<DebtWithHistory>>
    fun observeByType(type: DebtType): Flow<List<DebtWithHistory>>
    fun observeById(id: Long): Flow<DebtWithHistory?>
    suspend fun getById(id: Long): DebtWithHistory?
    suspend fun upsertDebt(debt: Debt): Long
    suspend fun createDebtAtomically(
        debt: Debt,
        draftId: String,
        createLinkedTransaction: (suspend () -> Unit)? = null,
    ): DebtCreationResult
    suspend fun deleteDebt(id: Long)
    suspend fun recordPayment(payment: DebtPayment): Long
    suspend fun recordPaymentAtomically(
        payment: DebtPayment,
        createLinkedTransaction: suspend () -> Long,
    ): Long
    suspend fun deletePayment(id: Long)
    suspend fun markSettled(debtId: Long, isSettled: Boolean)
    suspend fun getDebtsDueInRange(startMillis: Long, endMillis: Long): List<Debt>
}
