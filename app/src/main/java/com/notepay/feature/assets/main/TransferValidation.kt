package com.notepay.feature.assets.main

import com.notepay.domain.model.CurrencyConverter
import com.notepay.domain.money.CurrencyAmountParser
import com.notepay.domain.money.Money
import com.notepay.domain.shared.SharedWalletPermissionGuard
import java.math.BigDecimal
import java.util.Locale

/** Lỗi của form chuyển khoản, mỗi giá trị ứng với đúng một chỗ hiển thị trên form. */
enum class TransferError {
    InvalidWalletPair,
    InvalidAmount,
    MissingExchangeRate,
    PermissionDenied,
    SharedTransferUnsupported,
    Failed,
}

/**
 * Kết quả xác thực form. Chỉ nhánh [Valid] mang dữ liệu đã kiểm tra, nên nơi nhận không
 * phải kiểm tra null lần thứ hai rồi mới dám gọi use case.
 */
sealed interface TransferValidation {
    data class Valid(
        val from: WalletAssetItem,
        val to: WalletAssetItem,
        val outgoingAmount: Money,
        val incomingAmount: Money = outgoingAmount,
    ) : TransferValidation {
        val amount: Money get() = outgoingAmount
    }

    data class Invalid(
        val walletError: TransferError? = null,
        val amountError: TransferError? = null,
        val rateError: TransferError? = null,
        val permissionError: TransferError? = null,
    ) : TransferValidation
}

/**
 * Parses a user-entered string in [currencyCode] via [CurrencyAmountParser].
 */
fun parseCurrencyAmount(raw: String, currencyCode: String = "VND"): Money? =
    CurrencyAmountParser.parseToMoney(raw = raw, currencyCode = currencyCode)

/**
 * Chuỗi chữ số VND (không có dấu phân nhóm) → tiền, hoặc null nếu ngoài miền hợp lệ.
 */
fun parseWholeVnd(raw: String): Money? = parseCurrencyAmount(raw, "VND")

/**
 * Nguồn xác thực duy nhất cho form chuyển khoản: UI dùng để bật nút và hiện lỗi từng
 * trường, ViewModel dùng lại ngay trước khi ghi dữ liệu.
 */
fun validateTransfer(
    fromWalletId: Long?,
    toWalletId: Long?,
    amountInput: String,
    wallets: List<WalletAssetItem>,
    rates: Map<String, BigDecimal>? = null,
): TransferValidation {
    val from = wallets.firstOrNull { it.wallet.id == fromWalletId }
    val to = wallets.firstOrNull { it.wallet.id == toWalletId }
    val walletError = if (from == null || to == null || from.wallet.id == to.wallet.id) {
        TransferError.InvalidWalletPair
    } else {
        null
    }
    val hasValidPair = from != null && to != null && walletError == null
    val permissionError = when {
        hasValidPair && !canTransferBetween(from, to) -> TransferError.PermissionDenied
        hasValidPair && (from.wallet.isShared || to.wallet.isShared ||
            from.wallet.remoteId != null || to.wallet.remoteId != null) -> TransferError.SharedTransferUnsupported
        else -> null
    }

    val sourceCurrency = from?.wallet?.currencyCode ?: "VND"
    val outgoingAmount = parseCurrencyAmount(amountInput, sourceCurrency)
    val amountError = if (outgoingAmount == null) TransferError.InvalidAmount else null

    val isCrossCurrency = hasValidPair &&
        !from.wallet.currencyCode.equals(to.wallet.currencyCode, ignoreCase = true)

    val incomingAmount: Money? = when {
        !hasValidPair || outgoingAmount == null -> null
        !isCrossCurrency -> outgoingAmount
        else -> CurrencyConverter.convertCentsBetweenOrNull(
            amountCents = outgoingAmount.amountInCents,
            fromCode = from.wallet.currencyCode,
            toCode = to.wallet.currencyCode,
            rates = rates,
        )?.let(::Money)
    }

    val rateError = resolveRateError(
        isCrossCurrency = isCrossCurrency,
        from = from,
        to = to,
        outgoingAmount = outgoingAmount,
        incomingAmount = incomingAmount,
        rates = rates,
    )

    val hasBlockingError = walletError != null || permissionError != null || rateError != null
    if (hasBlockingError || from == null || to == null) {
        return TransferValidation.Invalid(
            walletError = walletError,
            amountError = amountError,
            rateError = rateError,
            permissionError = permissionError,
        )
    }
    if (outgoingAmount == null || incomingAmount == null) {
        return TransferValidation.Invalid(
            amountError = amountError,
            rateError = rateError,
        )
    }
    return TransferValidation.Valid(
        from = from,
        to = to,
        outgoingAmount = outgoingAmount,
        incomingAmount = incomingAmount,
    )
}

private fun canTransferBetween(from: WalletAssetItem, to: WalletAssetItem): Boolean =
    SharedWalletPermissionGuard.canAddTransaction(from.wallet) &&
        SharedWalletPermissionGuard.canAddTransaction(to.wallet)

private fun resolveRateError(
    isCrossCurrency: Boolean,
    from: WalletAssetItem?,
    to: WalletAssetItem?,
    outgoingAmount: Money?,
    incomingAmount: Money?,
    rates: Map<String, BigDecimal>?,
): TransferError? {
    if (!isCrossCurrency || from == null || to == null) return null
    if (outgoingAmount != null) {
        return if (incomingAmount == null) TransferError.MissingExchangeRate else null
    }
    val hasLiveRates = hasValidRateFor(from.wallet.currencyCode, rates) &&
        hasValidRateFor(to.wallet.currencyCode, rates)
    return if (hasLiveRates) null else TransferError.MissingExchangeRate
}

private fun hasValidRateFor(currencyCode: String, rates: Map<String, BigDecimal>?): Boolean {
    val codeUpper = currencyCode.uppercase(Locale.ROOT)
    if (codeUpper == "VND") return true
    return rates?.get(codeUpper)?.let { it > BigDecimal.ZERO } == true
}
