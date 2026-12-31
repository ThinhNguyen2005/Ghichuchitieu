package com.notepay.domain.usecase

import com.notepay.di.IoDispatcher
import com.notepay.domain.model.Category
import com.notepay.domain.model.CurrencyConverter
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.model.Wallet
import com.notepay.domain.model.SharedTransferUnsupportedException
import com.notepay.domain.money.Money
import com.notepay.domain.repository.TransactionRepository
import com.notepay.domain.repository.WalletRepository
import com.notepay.domain.shared.SharedTransactionSyncPort
import com.notepay.domain.shared.SharedWalletPermissionDeniedException
import com.notepay.domain.shared.SharedWalletPermissionGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.math.BigDecimal
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Instant
import javax.inject.Inject

/**
 * Chuyển tiền giữa hai ví của cùng người dùng (hỗ trợ đa tiền tệ và ví chung).
 *
 * Việc ghi cặp giao dịch nội bộ phải nằm trong cùng một transaction của database: nếu ví nguồn
 * bị trừ mà ví đích không được cộng thì người dùng mất tiền. Repository đảm bảo tính nguyên tử,
 * use case này chịu trách nhiệm kiểm tra quyền ví chung, quy đổi tỷ giá khi khác tiền tệ, và
 * dựng đúng hai bản ghi kèm đồng bộ ví chung nếu cần.
 *
 * [outgoingNote]/[incomingNote] do tầng hiển thị dịch sẵn (có tên ví), domain không phụ thuộc
 * Android resource.
 */
class TransferBetweenWalletsUseCase internal constructor(
    private val transactionRepository: TransactionRepository,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val walletRepository: WalletRepository? = null,
    private val sharedTransactionSyncPort: SharedTransactionSyncPort? = null,
) {
    @Inject
    constructor(
        transactionRepository: TransactionRepository,
        walletRepository: WalletRepository,
        sharedTransactionSyncPort: SharedTransactionSyncPort,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(transactionRepository, ioDispatcher, walletRepository, sharedTransactionSyncPort)

    suspend operator fun invoke(
        fromWalletId: Long,
        toWalletId: Long,
        amount: Money,
        outgoingNote: String,
        incomingNote: String,
        occurredAt: Instant = Clock.System.now(),
        incomingAmount: Money? = null,
        rates: Map<String, BigDecimal>? = null,
    ): Result<Unit> = try {
        require(fromWalletId != toWalletId) { "Cannot transfer to the same wallet" }
        require(amount.amountInCents > 0L) { "Transfer amount must be positive" }
        require(fromWalletId > 0L && toWalletId > 0L) { "Wallet IDs must be positive" }

        withContext(ioDispatcher) {
            val fromWallet = walletRepository?.let { repo ->
                requireNotNull(repo.getById(fromWalletId)) { "Source wallet $fromWalletId not found" }
            }
            val toWallet = walletRepository?.let { repo ->
                requireNotNull(repo.getById(toWalletId)) { "Target wallet $toWalletId not found" }
            }

            requireTransferPermissions(fromWallet, toWallet)
            if (fromWallet?.isShared == true || toWallet?.isShared == true ||
                fromWallet?.remoteId != null || toWallet?.remoteId != null
            ) throw SharedTransferUnsupportedException()
            requireTransferPermissions(fromWallet, toWallet)

            val resolvedIncomingAmount = resolveIncomingAmount(
                outgoingAmount = amount,
                fromWallet = fromWallet,
                toWallet = toWallet,
                explicitIncomingAmount = incomingAmount,
                rates = rates,
            )

            val groupId = UUID.randomUUID().toString()
            val rawOutgoing = Transaction(
                amount = amount,
                type = TransactionType.EXPENSE,
                category = Category.OTHER,
                note = outgoingNote,
                occurredAt = occurredAt,
                walletId = fromWalletId,
                isInternalTransfer = true,
                transferGroupId = groupId,
            )
            val rawIncoming = Transaction(
                amount = resolvedIncomingAmount,
                type = TransactionType.INCOME,
                category = Category.OTHER,
                note = incomingNote,
                occurredAt = occurredAt,
                walletId = toWalletId,
                isInternalTransfer = true,
                transferGroupId = groupId,
            )

            val syncPort = sharedTransactionSyncPort
            if (syncPort != null && fromWallet != null && toWallet != null) {
                val preparedOutgoing = syncPort.prepareTransactionForUpsert(fromWallet, rawOutgoing, existing = null)
                val preparedIncoming = syncPort.prepareTransactionForUpsert(toWallet, rawIncoming, existing = null)
                if (fromWallet.isShared || toWallet.isShared) {
                    syncPort.saveSharedTransferPair(fromWallet, toWallet) {
                        transactionRepository.upsertTransferPair(preparedOutgoing, preparedIncoming)
                    }
                } else {
                    transactionRepository.upsertTransferPair(preparedOutgoing, preparedIncoming)
                }
            } else {
                transactionRepository.upsertTransferPair(rawOutgoing, rawIncoming)
            }
            Result.success(Unit)
        }
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (error: Throwable) {
        Result.failure(error)
    }

    private fun requireTransferPermissions(fromWallet: Wallet?, toWallet: Wallet?) {
        if (fromWallet != null && !SharedWalletPermissionGuard.canAddTransaction(fromWallet)) {
            throw SharedWalletPermissionDeniedException(
                "Permission denied: role=${fromWallet.sharedRole} cannot transfer from wallet ${fromWallet.id}",
            )
        }
        if (toWallet != null && !SharedWalletPermissionGuard.canAddTransaction(toWallet)) {
            throw SharedWalletPermissionDeniedException(
                "Permission denied: role=${toWallet.sharedRole} cannot transfer into wallet ${toWallet.id}",
            )
        }
    }

    private fun resolveIncomingAmount(
        outgoingAmount: Money,
        fromWallet: Wallet?,
        toWallet: Wallet?,
        explicitIncomingAmount: Money?,
        rates: Map<String, BigDecimal>?,
    ): Money {
        if (fromWallet == null || toWallet == null) {
            val resolved = explicitIncomingAmount ?: outgoingAmount
            require(resolved.amountInCents > 0L) { "Incoming transfer amount must be positive" }
            return resolved
        }
        if (fromWallet.currencyCode.equals(toWallet.currencyCode, ignoreCase = true)) {
            val resolved = explicitIncomingAmount ?: outgoingAmount
            require(resolved == outgoingAmount) {
                "Same-currency transfer incoming amount must equal outgoing amount"
            }
            return resolved
        }
        if (explicitIncomingAmount != null) {
            require(explicitIncomingAmount.amountInCents > 0L) {
                "Cross-currency incoming transfer amount must be positive"
            }
            return explicitIncomingAmount
        }
        val convertedCents = CurrencyConverter.convertCentsBetweenOrNull(
            amountCents = outgoingAmount.amountInCents,
            fromCode = fromWallet.currencyCode,
            toCode = toWallet.currencyCode,
            rates = rates,
        ) ?: throw IllegalArgumentException(
            "Missing valid exchange rate between ${fromWallet.currencyCode} and ${toWallet.currencyCode}",
        )
        return Money(convertedCents)
    }
}
