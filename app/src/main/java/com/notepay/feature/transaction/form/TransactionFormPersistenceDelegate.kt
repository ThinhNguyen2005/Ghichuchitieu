package com.notepay.feature.transaction.form

import com.notepay.domain.model.ReconciledTransactionException
import android.content.Context
import android.net.Uri
import com.notepay.R
import com.notepay.ai.LocalImageScanResult
import com.notepay.ai.LocalTransactionImageScanner
import com.notepay.core.designsystem.feedback.FeedbackDuration
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.model.Wallet
import com.notepay.domain.money.Money
import com.notepay.domain.repository.TransactionRepository
import com.notepay.domain.shared.SharedWalletPermissionDeniedException
import com.notepay.domain.usecase.AddTransactionUseCase
import com.notepay.domain.usecase.SuggestCategoryUseCase
import com.notepay.feature.transaction.form.calculator.AmountParser
import com.notepay.feature.transaction.form.calculator.CalculatorState
import com.notepay.feature.transaction.form.validation.TransactionFormValidator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

/**
 * Persistence and receipt-scanning delegate extracted from [TransactionFormViewModel].
 * Uses [onRetrySave] callback rather than invoking `onEvent`, eliminating cyclic ViewModel calls.
 */
@Suppress("LongParameterList")
internal class TransactionFormPersistenceDelegate(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val context: Context,
    private val addTransactionUseCase: AddTransactionUseCase,
    private val transactionRepository: TransactionRepository,
    private val suggestCategoryUseCase: SuggestCategoryUseCase,
    private val imageScanner: LocalTransactionImageScanner,
    private val state: MutableStateFlow<TransactionFormUiState>,
    private val emitFeedback: suspend (UiFeedback) -> Unit,
    private val selectionGeneration: () -> Long,
    private val onDraftChanged: (TransactionFormUiState) -> Unit,
    private val onSavedResult: (TransactionFormSaveResult) -> Unit,
) {
    // Form input and scan completion both run in the ViewModel's main scope.
    private var amountEditedDuringScan = false
    private var noteEditedDuringScan = false

    fun onAmountEdited() {
        amountEditedDuringScan = true
    }

    fun onNoteEdited() {
        noteEditedDuringScan = true
    }

    fun scanImage(uri: Uri, isEditMode: Boolean) {
        if (state.value.isImageScanning || state.value.isSaving) return
        val startedFromCategoryStep = !isEditMode && state.value.step == TransactionFormStep.SELECT_CATEGORY
        val initialSelection = selectionGeneration()
        amountEditedDuringScan = false
        noteEditedDuringScan = false
        state.update {
            it.copy(
                isImageScanning = true,
                imageScanMessage = context.getString(R.string.image_scan_reading_device),
                step = if (startedFromCategoryStep) TransactionFormStep.DETAILS else it.step,
            )
        }
        scope.launch {
            val scanFeedback = try {
                val result = imageScanner.scan(uri)
                ensureActive()

                if (state.value.isSaving || selectionGeneration() != initialSelection) {
                    state.update { it.copy(isImageScanning = false, imageScanMessage = null) }
                    return@launch
                }

                val acceptedAmount = result.amountInput
                    ?.takeUnless { amountEditedDuringScan }
                    ?.let(AmountParser::parse)
                    ?.takeIf { it.amount != null }
                val feedback = feedbackForScan(result, amountAccepted = acceptedAmount != null)
                val scanNote = result.note?.takeIf { it.isNotBlank() }?.take(Transaction.MAX_NOTE_LENGTH)
                val draft = state.updateAndGet { current ->
                    val note = if (current.note.isBlank() && !noteEditedDuringScan) scanNote ?: current.note else current.note
                    val suggestion = if (!current.isCategoryExplicitlySelected && note != current.note) {
                        suggestCategoryUseCase.suggestDetailed(note, current.type == TransactionType.INCOME)
                    } else {
                        null
                    }
                    current.copy(
                        amountInput = acceptedAmount?.input ?: current.amountInput,
                        amount = acceptedAmount?.amount ?: current.amount,
                        note = note,
                        category = suggestion?.category ?: current.category,
                        isCategoryExplicitlySelected = current.isCategoryExplicitlySelected || startedFromCategoryStep,
                        suggestedCategory = suggestion?.category ?: current.suggestedCategory,
                        errors = acceptedAmount?.let { TransactionFormValidator.amountErrors(current.errors, it) } ?: current.errors,
                        isImageScanning = false,
                        imageScanMessage = feedback?.message,
                        calcState = acceptedAmount?.let { CalculatorState(currentOperand = it.input) } ?: current.calcState,
                    )
                }
                onDraftChanged(draft)
                feedback
            } catch (e: CancellationException) {
                state.update { it.copy(isImageScanning = false, imageScanMessage = null) }
                throw e
            } catch (_: Exception) {
                val readError = context.getString(R.string.image_scan_read_error)
                state.update { it.copy(isImageScanning = false, imageScanMessage = readError) }
                UiFeedback(message = readError, type = FeedbackType.Error)
            }
            scanFeedback?.let { emitFeedback(it) }
        }
    }

    private fun feedbackForScan(result: LocalImageScanResult, amountAccepted: Boolean): UiFeedback? = when {
        amountAccepted -> UiFeedback(message = result.message, type = FeedbackType.Success)
        result.isAiKeyOrQuotaError -> UiFeedback(
            message = result.message,
            type = FeedbackType.Error,
            actionLabel = context.getString(R.string.action_open_ai_settings),
            duration = FeedbackDuration.Long,
        )
        result.amountInput == null -> UiFeedback(message = result.message, type = FeedbackType.Warning)
        amountEditedDuringScan -> null
        else -> UiFeedback(
            message = context.getString(R.string.image_scan_amount_not_found),
            type = FeedbackType.Warning,
        )
    }

    fun saveNew(
        current: TransactionFormUiState,
        hasValidCategory: Boolean,
        onRetrySave: () -> Unit,
    ) {
        if (current.isSaving) return
        if (!hasValidCategory) {
            scope.launch {
                emitFeedback(UiFeedback(context.getString(R.string.transaction_validation_category), type = FeedbackType.Error))
            }
            return
        }
        val errors = TransactionFormValidator.validate(current.amount, current.walletId, current.note)
        if (errors.isNotEmpty()) {
            state.update { it.copy(errors = errors) }
            val amountMissing = current.amount == null || current.amount.amountInCents <= 0L
            val messageRes = when {
                amountMissing && current.walletId == null -> R.string.transaction_validation_amount_wallet
                amountMissing -> R.string.transaction_validation_amount
                current.walletId == null -> R.string.transaction_validation_wallet
                else -> R.string.transaction_validation_form
            }
            scope.launch { emitFeedback(UiFeedback(context.getString(messageRes), type = FeedbackType.Error)) }
            return
        }
        val amount = current.amount ?: return
        val walletId = current.walletId ?: return

        state.update { it.copy(isSaving = true, errors = emptySet()) }
        scope.launch(ioDispatcher) {
            val transaction = Transaction(
                amount = amount,
                type = current.type,
                category = current.category,
                note = current.note.trim(),
                occurredAt = current.occurredAt,
                walletId = walletId,
            )
            val result = addTransactionUseCase(transaction)
            val savedId = result.getOrNull()
            val targetWallet = current.availableWallets.firstOrNull { it.id == walletId }
            if (savedId != null) {
                publishSaved(
                    transactionId = savedId,
                    transaction = transaction,
                    targetWallet = targetWallet,
                    isShared = targetWallet?.isShared == true,
                    successMessage = R.string.feedback_transaction_created,
                )
            } else {
                state.update { it.copy(isSaving = false) }
                val isPermissionError = result.exceptionOrNull() is SharedWalletPermissionDeniedException
                val errMsgRes = if (isPermissionError) {
                    R.string.shared_wallet_viewer_cannot_write
                } else {
                    R.string.feedback_transaction_save_failed
                }
                emitFeedback(
                    UiFeedback(
                        message = context.getString(errMsgRes),
                        actionLabel = if (!isPermissionError) context.getString(R.string.action_retry) else null,
                        type = FeedbackType.Error,
                        duration = if (!isPermissionError) FeedbackDuration.Long else FeedbackDuration.Short,
                        onAction = if (!isPermissionError) onRetrySave else null,
                    ),
                )
            }
        }
    }

    fun saveEdit(
        current: TransactionFormUiState,
        original: Transaction?,
        onRetrySave: () -> Unit,
    ) {
        if (current.isSaving) return
        val tx = original ?: return
        if (tx.isInternalTransfer) {
            scope.launch { emitFeedback(UiFeedback(context.getString(R.string.error_transfer_read_only), type = FeedbackType.Error)) }
            return
        }
        val cents = if (current.isAutoCapture) tx.amount.amountInCents else current.amount?.amountInCents ?: 0L
        if (cents <= 0) {
            scope.launch { emitFeedback(UiFeedback(context.getString(R.string.error_amount_positive), type = FeedbackType.Error)) }
            return
        }
        state.update { it.copy(isSaving = true) }
        scope.launch(ioDispatcher) {
            try {
                val newOccurredAt = mergeDateWithOriginalTime(tx.occurredAt, current.occurredAt)
                val updated = tx.copy(
                    amount = Money(cents),
                    category = current.category,
                    note = if (current.isAutoCapture) tx.note else current.note,
                    occurredAt = newOccurredAt,
                )
                val targetWallet = current.availableWallets.firstOrNull { it.id == tx.walletId }
                val isShared = targetWallet?.isShared == true
                if (isShared) addTransactionUseCase(updated).getOrThrow() else transactionRepository.upsert(updated)
                publishSaved(
                    transactionId = tx.id,
                    transaction = updated,
                    targetWallet = targetWallet,
                    isShared = isShared,
                    successMessage = R.string.feedback_transaction_updated,
                )
            } catch (e: CancellationException) {
                state.update { it.copy(isSaving = false) }
                throw e
            } catch (_: SharedWalletPermissionDeniedException) {
                state.update { it.copy(isSaving = false) }
                emitFeedback(UiFeedback(context.getString(R.string.shared_wallet_viewer_cannot_write), type = FeedbackType.Error))
            } catch (_: ReconciledTransactionException) {
                state.update { it.copy(isSaving = false) }
                emitFeedback(UiFeedback(context.getString(R.string.feedback_reconciliation_locked), type = FeedbackType.Error))
            } catch (_: Exception) {
                state.update { it.copy(isSaving = false) }
                emitFeedback(
                    UiFeedback(
                        message = context.getString(R.string.feedback_transaction_update_failed),
                        actionLabel = context.getString(R.string.action_retry),
                        type = FeedbackType.Error,
                        duration = FeedbackDuration.Long,
                        onAction = onRetrySave,
                    ),
                )
            }
        }
    }

    private suspend fun publishSaved(
        transactionId: Long,
        transaction: Transaction,
        targetWallet: Wallet?,
        isShared: Boolean,
        successMessage: Int,
    ) {
        try {
            suggestCategoryUseCase.learn(
                note = transaction.note,
                categoryId = transaction.category.id,
                isIncome = transaction.type == TransactionType.INCOME,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Non-critical category learning failure should not block saving the transaction.
        }
        val followUpWarning = BudgetThresholdAlertChecker.evaluate(
            context = context,
            transactionRepository = transactionRepository,
            transaction = transaction,
            wallet = targetWallet,
        )
        onSavedResult(
            TransactionFormSaveResult(
                transactionId = transactionId,
                feedback = UiFeedback(
                    message = context.getString(if (isShared) R.string.feedback_transaction_pending_sync else successMessage),
                    type = if (isShared) FeedbackType.Pending else FeedbackType.Success,
                ),
                followUpWarning = followUpWarning,
            ),
        )
    }

    private fun mergeDateWithOriginalTime(originalInstant: Instant, chosenInstant: Instant): Instant {
        val zone = TimeZone.currentSystemDefault()
        val oldLocal = originalInstant.toLocalDateTime(zone)
        val newLocal = chosenInstant.toLocalDateTime(zone)
        return LocalDateTime(
            date = LocalDate(newLocal.year, newLocal.month.number, newLocal.day),
            time = LocalTime(oldLocal.hour, oldLocal.minute, oldLocal.second, oldLocal.nanosecond),
        ).toInstant(zone)
    }
}
