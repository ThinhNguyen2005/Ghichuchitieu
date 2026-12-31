package com.notepay.feature.assets.main

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import com.notepay.R
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.domain.model.CurrencyConverter
import com.notepay.domain.model.TransactionNotePolicy
import com.notepay.domain.shared.SharedWalletPermissionDeniedException
import com.notepay.domain.usecase.TransferBetweenWalletsUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

/**
 * Shared transfer-sheet state holder and validation/submission controller used by both
 * [AssetsViewModel] and [QuickTransferViewModel], with optional [SavedStateHandle] persistence
 * for Process Death survival.
 */
internal class TransferFormController(
    private val scope: CoroutineScope,
    private val context: Context,
    private val transferBetweenWalletsUseCase: TransferBetweenWalletsUseCase,
    private val walletsProvider: () -> List<WalletAssetItem>,
    private val onFeedback: (UiFeedback) -> Unit,
    private val savedStateHandle: SavedStateHandle? = null,
    private val ratesProvider: () -> Map<String, BigDecimal>? = { null },
    private val ledgerOrigin: com.notepay.data.local.LedgerUiOrigin = com.notepay.data.local.LedgerUiOrigin(null),
) {
    private val _form = MutableStateFlow(restoreInitialState())
    val form: StateFlow<TransferFormState> = _form.asStateFlow()

    fun open(fromWalletId: Long? = null) {
        if (_form.value.isSubmitting) return
        val currentWallets = walletsProvider()
        val fromId = fromWalletId ?: currentWallets.firstOrNull()?.wallet?.id
        val toId = currentWallets.firstOrNull { it.wallet.id != fromId }?.wallet?.id
        updateFormState {
            TransferFormState(
                isVisible = true,
                fromWalletId = fromId,
                toWalletId = toId,
            )
        }
    }

    fun syncAvailableWallets(wallets: List<WalletAssetItem>) {
        if (wallets.isEmpty()) return
        updateFormState { state ->
            if (!state.isVisible || state.isSubmitting) return@updateFormState state
            if (state.fromWalletId != null || state.toWalletId != null) return@updateFormState state
            val fromId = wallets.first().wallet.id
            val toId = wallets.firstOrNull { it.wallet.id != fromId }?.wallet?.id
            state.copy(fromWalletId = fromId, toWalletId = toId)
        }
    }

    fun openPayCreditCard(walletId: Long) {
        if (_form.value.isSubmitting) return
        val currentWallets = walletsProvider()
        val target = currentWallets.firstOrNull { it.wallet.id == walletId } ?: return
        val fromWallet = currentWallets.firstOrNull {
            it.wallet.isAsset &&
                it.wallet.id != walletId &&
                it.wallet.currencyCode.equals(target.wallet.currencyCode, ignoreCase = true)
        } ?: currentWallets.firstOrNull { it.wallet.isAsset && it.wallet.id != walletId }
        val fromId = fromWallet?.wallet?.id
        val debtCents = if (target.balance.amountInCents < 0L) -target.balance.amountInCents else 0L
        val sourceCurrency = fromWallet?.wallet?.currencyCode ?: target.wallet.currencyCode
        val defaultCents = resolvePayCardDefaultCents(
            debtCents = debtCents,
            targetCurrency = target.wallet.currencyCode,
            sourceCurrency = sourceCurrency,
        )
        val defaultAmount = formatEditableAmount(defaultCents, sourceCurrency)
        updateFormState {
            TransferFormState(
                isVisible = true,
                fromWalletId = fromId,
                toWalletId = walletId,
                amountInput = defaultAmount,
                note = "${context.getString(R.string.assets_card_action_pay_card)}: ${target.wallet.name}",
            )
        }
    }

    fun close() {
        updateFormState { state ->
            if (state.isSubmitting) state else state.copy(isVisible = false)
        }
    }

    fun onFromWalletChanged(walletId: Long) {
        val currentWallets = walletsProvider()
        val walletIds = currentWallets.map { it.wallet.id }
        val newFromCurrency = currentWallets
            .firstOrNull { it.wallet.id == walletId }
            ?.wallet
            ?.currencyCode
            ?.uppercase(Locale.ROOT)
            ?: "VND"
        val isZeroDecimal = newFromCurrency in CurrencyConverter.zeroDecimalCurrencies
        updateFormState { state ->
            if (state.isSubmitting) return@updateFormState state
            val nextTo = if (state.toWalletId == walletId) {
                walletIds.firstOrNull { it != walletId }
            } else {
                state.toWalletId
            }
            val nextAmount = if (isZeroDecimal) {
                state.amountInput.substringBefore('.').substringBefore(',').filter(Char::isDigit)
            } else {
                sanitizeDecimalAmountInput(state.amountInput)
            }
            state.copy(
                fromWalletId = walletId,
                toWalletId = nextTo,
                amountInput = nextAmount,
                submitError = null,
            )
        }
    }

    fun onToWalletChanged(walletId: Long) {
        updateFormState { state ->
            if (state.isSubmitting) state else state.copy(toWalletId = walletId, submitError = null)
        }
    }

    fun onAmountChanged(input: String) {
        updateFormState { state ->
            if (state.isSubmitting) {
                state
            } else {
                val sourceCurrency = walletsProvider()
                    .firstOrNull { it.wallet.id == state.fromWalletId }
                    ?.wallet
                    ?.currencyCode
                    ?.uppercase(Locale.ROOT)
                    ?: "VND"
                val sanitized = if (sourceCurrency in CurrencyConverter.zeroDecimalCurrencies) {
                    input.filter(Char::isDigit)
                } else {
                    sanitizeDecimalAmountInput(input)
                }
                state.copy(amountInput = sanitized, submitError = null)
            }
        }
    }

    fun onNoteChanged(note: String) {
        updateFormState { state ->
            if (state.isSubmitting) state else state.copy(note = note)
        }
    }

    fun executeTransfer() {
        val current = _form.value
        if (current.isSubmitting) return
        when (
            val validation = validateTransfer(
                fromWalletId = current.fromWalletId,
                toWalletId = current.toWalletId,
                amountInput = current.amountInput,
                wallets = walletsProvider(),
                rates = ratesProvider(),
            )
        ) {
            is TransferValidation.Invalid -> Unit
            is TransferValidation.Valid -> submitTransfer(validation, current.note)
        }
    }

    private fun submitTransfer(transfer: TransferValidation.Valid, rawNote: String) {
        val noteText = rawNote.ifBlank { context.getString(R.string.transfer_note_default) }
        updateFormState { it.copy(isSubmitting = true, submitError = null) }
        scope.launch {
            try {
                val result = ledgerOrigin.result { transferBetweenWalletsUseCase(
                    fromWalletId = transfer.from.wallet.id,
                    toWalletId = transfer.to.wallet.id,
                    amount = transfer.outgoingAmount,
                    outgoingNote = TransactionNotePolicy.truncate(
                        context.getString(R.string.transfer_note_to, transfer.to.wallet.name, noteText),
                    ),
                    incomingNote = TransactionNotePolicy.truncate(
                        context.getString(R.string.transfer_note_from, transfer.from.wallet.name, noteText),
                    ),
                    incomingAmount = transfer.incomingAmount,
                    rates = ratesProvider(),
                ).getOrThrow() }
                if (result.isSuccess) {
                    updateFormState { TransferFormState() }
                    onFeedback(
                        UiFeedback(
                            message = context.getString(R.string.feedback_transfer_success),
                            type = FeedbackType.Success,
                        ),
                    )
                } else {
                    val submitError = mapSubmitError(result.exceptionOrNull())
                    updateFormState { it.copy(submitError = submitError) }
                }
            } catch (cancelled: CancellationException) {
                updateFormState { TransferFormState() }
                throw cancelled
            } catch (error: Exception) {
                updateFormState { it.copy(submitError = mapSubmitError(error)) }
            } finally {
                updateFormState { it.copy(isSubmitting = false) }
            }
        }
    }

    private fun mapSubmitError(error: Throwable?): TransferError = when (error) {
        is com.notepay.domain.model.StaleLedgerDraftException -> TransferError.Failed
        is com.notepay.domain.model.SharedTransferUnsupportedException -> TransferError.SharedTransferUnsupported
        is SharedWalletPermissionDeniedException -> TransferError.PermissionDenied
        else -> TransferError.Failed
    }

    private fun resolvePayCardDefaultCents(
        debtCents: Long,
        targetCurrency: String,
        sourceCurrency: String,
    ): Long {
        if (debtCents <= 0L) return 0L
        if (targetCurrency.equals(sourceCurrency, ignoreCase = true)) return debtCents
        return CurrencyConverter.convertCentsBetweenOrNull(
            amountCents = debtCents,
            fromCode = targetCurrency,
            toCode = sourceCurrency,
            rates = ratesProvider(),
        ) ?: 0L
    }

    private fun formatEditableAmount(cents: Long, currencyCode: String): String {
        if (cents <= 0L) return ""
        val codeUpper = currencyCode.uppercase(Locale.ROOT)
        if (codeUpper in CurrencyConverter.zeroDecimalCurrencies) {
            return BigDecimal.valueOf(cents)
                .movePointLeft(2)
                .setScale(0, RoundingMode.HALF_UP)
                .toPlainString()
        }
        return if (cents % 100L == 0L) {
            (cents / 100L).toString()
        } else {
            BigDecimal.valueOf(cents)
                .movePointLeft(2)
                .setScale(2, RoundingMode.UNNECESSARY)
                .toPlainString()
        }
    }

    private fun sanitizeDecimalAmountInput(input: String): String {
        val builder = StringBuilder(input.length)
        var hasDot = false
        var decimalDigits = 0
        for (ch in input) {
            when {
                ch.isDigit() -> {
                    if (!hasDot) {
                        builder.append(ch)
                    } else if (decimalDigits < MAX_DECIMAL_DIGITS) {
                        builder.append(ch)
                        decimalDigits++
                    }
                }
                (ch == '.' || ch == ',') && !hasDot -> {
                    if (builder.isEmpty()) builder.append('0')
                    builder.append('.')
                    hasDot = true
                }
            }
        }
        return builder.toString()
    }

    private inline fun updateFormState(transform: (TransferFormState) -> TransferFormState) {
        var nextState: TransferFormState? = null
        _form.update { current ->
            transform(current).also { nextState = it }
        }
        nextState?.let(::persistState)
    }

    private fun restoreInitialState(): TransferFormState {
        val handle = savedStateHandle ?: return TransferFormState()
        if (handle.get<Boolean>(KEY_SUBMITTING) == true) return TransferFormState()
        return TransferFormState(
            isVisible = handle.get<Boolean>(KEY_VISIBLE) == true,
            fromWalletId = handle.get<Long?>(KEY_FROM_ID),
            toWalletId = handle.get<Long?>(KEY_TO_ID),
            amountInput = handle.get<String>(KEY_AMOUNT).orEmpty(),
            note = handle.get<String>(KEY_NOTE).orEmpty(),
        )
    }

    private fun persistState(state: TransferFormState) {
        val handle = savedStateHandle ?: return
        handle[KEY_SUBMITTING] = state.isSubmitting
        handle[KEY_VISIBLE] = state.isVisible
        handle[KEY_FROM_ID] = state.fromWalletId
        handle[KEY_TO_ID] = state.toWalletId
        handle[KEY_AMOUNT] = state.amountInput
        handle[KEY_NOTE] = state.note
    }

    private companion object {
        const val MAX_DECIMAL_DIGITS = 2
        const val KEY_SUBMITTING = "transfer_form_submitting"
        const val KEY_VISIBLE = "transfer_form_visible"
        const val KEY_FROM_ID = "transfer_form_from_id"
        const val KEY_TO_ID = "transfer_form_to_id"
        const val KEY_AMOUNT = "transfer_form_amount"
        const val KEY_NOTE = "transfer_form_note"
    }
}
