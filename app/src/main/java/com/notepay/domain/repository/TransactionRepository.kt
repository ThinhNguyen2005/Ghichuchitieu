package com.notepay.domain.repository

import com.notepay.domain.model.Transaction
import kotlinx.coroutines.flow.Flow

/**
 * Interface thuần Kotlin — domain layer không phụ thuộc Room.
 * Implementation nằm ở data layer.
 */
interface TransactionRepository {
    /** Observe tất cả giao dịch, mới nhất trước. */
    fun observeAll(): Flow<List<Transaction>>

    /** Observe giao dịch trong khoảng thời gian [startMillis]..[endMillis]. */
    fun observeByRange(startMillis: Long, endMillis: Long): Flow<List<Transaction>>

    /** Observe tất cả thời điểm tạo giao dịch (dùng cho tính streak). */
    fun observeAllCreatedDates(): Flow<List<kotlin.time.Instant>>

    /** Observe thống kê tổng hợp theo ví (income/expense all-time + tháng hiện tại). */
    fun observeWalletStats(monthStartMillis: Long, monthEndMillis: Long): Flow<List<com.notepay.domain.model.WalletStats>>

    /** Observe giao dịch gần đây không phải internal transfer (cho biểu đồ trend). */
    fun observeRecentNonTransfers(sinceMillis: Long): Flow<List<Transaction>>

    /** Observe giao dịch trong 1 tháng cụ thể (1-indexed). */
    fun observeByMonth(year: Int, month: Int): Flow<List<Transaction>>

    /** Observe giao dịch theo ví + tháng (wallet isolation). */
    fun observeByWalletAndMonth(walletId: Long, year: Int, month: Int): Flow<List<Transaction>>

    /** Observe tổng hợp theo ví, real-time. */
    fun observeByWallet(walletId: Long): Flow<List<Transaction>>

    /** Observe một giao dịch, real-time. */
    fun observeById(id: Long): Flow<Transaction?>

    suspend fun getById(id: Long): Transaction?

    suspend fun getByOperationId(operationId: String): Transaction?

    /** Insert hoặc update. Trả về row id. */
    suspend fun upsert(transaction: Transaction): Long

    /** Writes a transaction whose enclosing operation will refresh widgets after commit. */
    suspend fun upsertInTransaction(transaction: Transaction): Long

    /** Insert an approved notification capture once for its stable operation ID. */
    suspend fun upsertPendingAutoCapture(transaction: Transaction): Long

    /**
     * Ghi cặp giao dịch chuyển khoản nội bộ (trừ ví nguồn + cộng ví đích) trong
     * MỘT transaction của database: hoặc cả hai cùng vào, hoặc không giao dịch nào.
     * Trả về cặp `(outgoingId, incomingId)`.
     */
    suspend fun upsertTransferPair(outgoing: Transaction, incoming: Transaction): Pair<Long, Long>

    /**
     * Atomically marks [existingTxId] as an internal transfer and inserts [counterTransaction]
     * sharing a newly generated transfer group ID. Returns `(existingTxId, counterId)`.
     */
    suspend fun linkAsInternalTransferPair(
        existingTxId: Long,
        counterTransaction: Transaction,
    ): Result<Pair<Long, Long>>

    suspend fun delete(id: Long)

    /**
     * Tìm giao dịch có note chứa [noteKeyword] trong khoảng [fromMillis]..[toMillis].
     * Dùng để phát hiện hóa đơn định kỳ (Case 6).
     */
    suspend fun findRecentSimilar(noteKeyword: String, fromMillis: Long, toMillis: Long): List<Transaction>
}
