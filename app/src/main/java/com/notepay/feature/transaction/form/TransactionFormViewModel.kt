package com.notepay.feature.transaction.form

import android.content.Context
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.notepay.R
import com.notepay.ai.LocalTransactionImageScanner
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.core.navigation.Route
import com.notepay.di.IoDispatcher
import com.notepay.domain.model.Category
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.money.Money
import com.notepay.domain.repository.CategoryRepository
import com.notepay.domain.repository.TransactionRepository
import com.notepay.domain.repository.WalletRepository
import com.notepay.domain.shared.SharedWalletPermissionGuard
import com.notepay.domain.usecase.AddTransactionUseCase
import com.notepay.domain.usecase.SuggestCategoryUseCase
import com.notepay.feature.transaction.component.CalcKey
import com.notepay.feature.transaction.form.calculator.CalculatorEngine
import com.notepay.feature.transaction.form.calculator.CalculatorError
import com.notepay.feature.transaction.form.calculator.CalculatorState
import com.notepay.feature.transaction.form.mapper.CategorySuggestionUiMapper
import com.notepay.feature.transaction.form.validation.FieldError
import com.notepay.feature.transaction.form.validation.TransactionFormValidator
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.math.BigDecimal
import java.util.UUID
import javax.inject.Inject
import kotlin.time.Clock
import kotlin.time.Instant

@HiltViewModel
@Suppress("LongParameterList")
class TransactionFormViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val addTransactionUseCase: AddTransactionUseCase,
    private val transactionRepository: TransactionRepository,
    private val walletRepository: WalletRepository,
    private val categoryRepository: CategoryRepository,
    private val suggestCategoryUseCase: SuggestCategoryUseCase,
    private val imageScanner: LocalTransactionImageScanner,
    @param:ApplicationContext private val context: Context,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : ViewModel() {

    // ID từ SavedStateHandle: null → Add mode, non-null → Edit mode
    private val transactionId: Long? = savedStateHandle.get<Long>(Route.EditTransaction.ARG_ID)?.takeIf { it > 0 }
    val isEditMode: Boolean = transactionId != null
    private val draftStore = TransactionFormDraftStore(savedStateHandle, isEditMode = isEditMode)

    // Lưu transaction gốc khi edit để tránh mất các field không hiển thị trên form
    private var originalTransaction: Transaction? = null
    private var selectionGeneration: Long = 0L
    private var pendingCreatedCategoryId: String? = null
    private var pendingRestoredCategoryId: String? = draftStore.pendingCategoryId

    private val _state = MutableStateFlow(draftStore.initialState)
    val state = _state.asStateFlow()

    private val _feedback = MutableSharedFlow<UiFeedback>(extraBufferCapacity = 1)
    val feedback = _feedback.asSharedFlow()
    private val _savedTransaction = MutableStateFlow<TransactionFormSaveResult?>(null)
    val savedTransaction = _savedTransaction.asStateFlow()

    private val persistenceDelegate = TransactionFormPersistenceDelegate(
        scope = viewModelScope,
        ioDispatcher = ioDispatcher,
        context = context,
        addTransactionUseCase = addTransactionUseCase,
        transactionRepository = transactionRepository,
        suggestCategoryUseCase = suggestCategoryUseCase,
        imageScanner = imageScanner,
        state = _state,
        emitFeedback = { _feedback.emit(it) },
        onSavedResult = {
            draftStore.sync(null)
            _savedTransaction.value = it
        },
    )

    init {
        loadWallets()
        observeCategories()
        if (isEditMode) {
            loadExistingTransaction(checkNotNull(transactionId))
        }
    }

    fun onEvent(event: TransactionFormUiEvent) {
        when (event) {
            is TransactionFormUiEvent.CalcKeyPressed       -> handleCalcKey(event.key)
            is TransactionFormUiEvent.QuickAmountSelected  -> applyQuickAmount(event.amountVnd)
            TransactionFormUiEvent.BackspaceLong           -> clearCalc()
            is TransactionFormUiEvent.TypeChanged          -> updateType(event.type)
            is TransactionFormUiEvent.CategorySelected     -> updateCategory(event.category)
            TransactionFormUiEvent.OpenCategorySelection   -> openCategorySelection()
            is TransactionFormUiEvent.NoteChanged          -> updateNote(event.note)
            is TransactionFormUiEvent.DateChanged          -> updateDate(event.instant)
            is TransactionFormUiEvent.WalletChanged        -> updateWallet(event.walletId)
            is TransactionFormUiEvent.ImagePicked          -> scanImage(event.uri)
            is TransactionFormUiEvent.CreateCategory       -> createCategory(
                displayName = event.displayName,
                colorArgb = event.colorArgb,
                iconId = event.iconId,
                isIncome = event.isIncome,
            )
            is TransactionFormUiEvent.SetDatePickerVisible     -> _state.update { it.copy(isDatePickerOpen = event.visible) }
            is TransactionFormUiEvent.SetWalletPickerVisible   -> _state.update { it.copy(isWalletPickerOpen = event.visible) }
            is TransactionFormUiEvent.SetCategoryPickerVisible -> _state.update { it.copy(isCategoryPickerOpen = event.visible) }
            is TransactionFormUiEvent.SetNoteSheetVisible      -> _state.update { it.copy(isNoteSheetOpen = event.visible) }
            TransactionFormUiEvent.Save                        -> save()
        }
    }

    // ── Khởi tạo dữ liệu ─────────────────────────────────────────────────────

    private fun loadWallets() {
        viewModelScope.launch(ioDispatcher) {
            val allWallets = walletRepository.observeAll().first()
            val writableWallets = if (isEditMode) {
                allWallets
            } else {
                allWallets.filter { SharedWalletPermissionGuard.canAddTransaction(it) }
            }
            val activeWallet = walletRepository.observeActive().first()
                ?.takeIf { isEditMode || SharedWalletPermissionGuard.canAddTransaction(it) }
            val hasReadOnlyOnly = !isEditMode &&
                writableWallets.isEmpty() &&
                allWallets.any { !SharedWalletPermissionGuard.canAddTransaction(it) }
            _state.update {
                it.copy(
                    availableWallets = writableWallets,
                    hasReadOnlyWalletsOnly = hasReadOnlyOnly,
                    walletId = it.walletId ?: activeWallet?.id ?: writableWallets.firstOrNull()?.id,
                )
            }
        }
    }

    private fun observeCategories() {
        viewModelScope.launch(ioDispatcher) {
            suggestCategoryUseCase.warmUp()
            categoryRepository.observeCategories().collect { list ->
                if (pendingCreatedCategoryId != null && list.any { it.id == pendingCreatedCategoryId }) {
                    pendingCreatedCategoryId = null
                }
                _state.update { current ->
                    val restoredCategory = pendingRestoredCategoryId?.let { targetId ->
                        list.firstOrNull {
                            it.id == targetId && it.isIncome == (current.type == TransactionType.INCOME)
                        }
                    }
                    if (pendingRestoredCategoryId != null) {
                        pendingRestoredCategoryId = null
                    }
                    val effectiveCategory = restoredCategory ?: current.category
                    val confirmedRemoved = !isEditMode &&
                        current.isCategoryExplicitlySelected &&
                        effectiveCategory.id != pendingCreatedCategoryId &&
                        list.none {
                            it.id == effectiveCategory.id &&
                                it.isIncome == (current.type == TransactionType.INCOME)
                        }
                    if (confirmedRemoved) {
                        current.copy(
                            availableCategories = list,
                            hasLoadedCategories = true,
                            step = TransactionFormStep.SELECT_CATEGORY,
                            isCategoryExplicitlySelected = false,
                            category = defaultCategoryFor(current.type),
                        )
                    } else {
                        current.copy(
                            availableCategories = list,
                            hasLoadedCategories = true,
                            category = effectiveCategory,
                        )
                    }
                }
            }
        }
    }

    private fun loadExistingTransaction(id: Long) {
        viewModelScope.launch(ioDispatcher) {
            val tx = transactionRepository.getById(id)
            val initialCategories = categoryRepository.observeCategories().firstOrNull() ?: emptyList()

            if (tx == null) {
                _state.update { it.copy(isLoading = false) }
                _feedback.tryEmit(
                    UiFeedback(context.getString(R.string.error_transaction_not_found), type = FeedbackType.Error),
                )
                return@launch
            }

            originalTransaction = tx
            val isIncome = tx.type == TransactionType.INCOME
            val amountLong = tx.amount.toMajorUnitLong()
            val calcState = CalculatorState(currentOperand = amountLong.toString())

            _state.update { current ->
                if (draftStore.hasRestoredDraft) {
                    val restoredCat = pendingRestoredCategoryId
                        ?.let { targetId -> initialCategories.firstOrNull { it.id == targetId } }
                        ?: current.category
                    pendingRestoredCategoryId = null
                    val activeNote = if (tx.isAutoCapture) tx.note else current.note
                    val suggestion = suggestCategoryUseCase.suggestDetailed(activeNote, current.type == TransactionType.INCOME)
                    current.copy(
                        step = TransactionFormStep.DETAILS,
                        isLoading = false,
                        hasLoadedCategories = initialCategories.isNotEmpty() || current.hasLoadedCategories,
                        isAutoCapture = tx.isAutoCapture,
                        amountInput = if (tx.isAutoCapture) amountLong.toString() else current.amountInput,
                        amount = if (tx.isAutoCapture) tx.amount else current.amount,
                        calcState = if (tx.isAutoCapture) calcState else current.calcState,
                        category = restoredCat,
                        isCategoryExplicitlySelected = true,
                        note = activeNote,
                        walletId = current.walletId ?: tx.walletId,
                        availableCategories = initialCategories,
                        suggestedCategory = suggestion?.category,
                        suggestionReason = suggestion?.reason?.let { r -> CategorySuggestionUiMapper.toText(context, r) },
                    )
                } else {
                    val initialSuggestion = suggestCategoryUseCase.suggestDetailed(tx.note, isIncome)
                    current.copy(
                        step = TransactionFormStep.DETAILS,
                        isLoading = false,
                        hasLoadedCategories = initialCategories.isNotEmpty() || current.hasLoadedCategories,
                        isAutoCapture = tx.isAutoCapture,
                        amountInput = amountLong.toString(),
                        amount = tx.amount,
                        calcState = calcState,
                        type = tx.type,
                        category = tx.category,
                        isCategoryExplicitlySelected = true,
                        note = tx.note,
                        occurredAt = tx.occurredAt,
                        walletId = tx.walletId,
                        availableCategories = initialCategories,
                        suggestedCategory = initialSuggestion?.category,
                        suggestionReason = initialSuggestion?.reason?.let { r -> CategorySuggestionUiMapper.toText(context, r) },
                    )
                }
            }
        }
    }

    // ── Calculator keypad ─────────────────────────────────────────────────────

    private fun handleCalcKey(key: CalcKey) {
        val currentState = _state.value
        if (currentState.isEditMode && currentState.isAutoCapture && key != CalcKey.Save) return
        if (key == CalcKey.Save) {
            save()
            return
        }
        val current = currentState.calcState
        val next = when (key) {
            is CalcKey.Digit    -> CalculatorEngine.appendDigit(current, key.value)
            is CalcKey.Operator -> CalculatorEngine.applyOperator(current, key.symbol)
            CalcKey.Equals      -> CalculatorEngine.equals(current)
            CalcKey.ThreeZeros  -> CalculatorEngine.appendThreeZeros(current)
            CalcKey.Backspace   -> CalculatorEngine.backspace(current)
            // Date / Note / Save: xử lý ở Screen layer qua SetXxxVisible / Save events
            CalcKey.Date, CalcKey.Note, CalcKey.Save -> current
        }
        commitCalcState(next)
        if (next.error == CalculatorError.DIVISION_BY_ZERO) {
            _feedback.tryEmit(
                UiFeedback(context.getString(R.string.error_division_by_zero), type = FeedbackType.Error),
            )
        }
    }

    private fun clearCalc() {
        val currentState = _state.value
        if (currentState.isEditMode && currentState.isAutoCapture) return
        commitCalcState(CalculatorEngine.clear())
    }

    private fun applyQuickAmount(amountVnd: Long) {
        if (amountVnd <= 0L) return
        val currentState = _state.value
        if (currentState.isEditMode && currentState.isAutoCapture) return
        val currentCalc = currentState.calcState
        val nextCalc = if (currentCalc.leftOperand != null && currentCalc.pendingOperator != null) {
            currentCalc.copy(
                currentOperand = amountVnd.toString(),
                awaitingRightOperand = false,
                justEvaluated = false,
                error = null,
            )
        } else {
            CalculatorState(currentOperand = amountVnd.toString())
        }
        commitCalcState(nextCalc)
    }

    private fun commitCalcState(calc: CalculatorState) {
        val majorUnits = CalculatorEngine.previewMajorUnits(calc)
        val amountInCents = if (majorUnits != null && majorUnits > 0L) majorUnits * 100L else 0L
        val money = if (amountInCents > 0L) Money(amountInCents) else null

        val next = _state.updateAndGet {
            it.copy(
                calcState = calc,
                amountInput = calc.currentOperand,
                amount = money,
                errors = TransactionFormValidator.amountErrors(it.errors, amountInCents),
            )
        }
        draftStore.sync(next)
    }

    // ── Form field handlers ───────────────────────────────────────────────────

    private fun updateType(type: TransactionType) {
        val current = _state.value
        if (!isEditMode && current.type == type) return
        selectionGeneration++
        if (!isEditMode) {
            pendingCreatedCategoryId = null
        }
        val suggestion = suggestCategoryUseCase.suggestDetailed(current.note, type == TransactionType.INCOME)
        val next = _state.updateAndGet {
            it.copy(
                type = type,
                step = if (isEditMode) TransactionFormStep.DETAILS else TransactionFormStep.SELECT_CATEGORY,
                category = suggestion?.category ?: defaultCategoryFor(type),
                isCategoryExplicitlySelected = false,
                suggestedCategory = suggestion?.category,
                suggestionReason = suggestion?.reason?.let { r -> CategorySuggestionUiMapper.toText(context, r) },
            )
        }
        draftStore.sync(next)
    }

    private fun updateCategory(category: Category) {
        val current = _state.value
        if (!isEditMode) {
            if (current.step != TransactionFormStep.SELECT_CATEGORY) return
            if (!isCategoryValidForType(category, current.type, current.availableCategories, current.hasLoadedCategories)) {
                return
            }
            selectionGeneration++
            if (pendingCreatedCategoryId != category.id) {
                pendingCreatedCategoryId = null
            }
            val next = _state.updateAndGet {
                it.copy(
                    category = category,
                    isCategoryExplicitlySelected = true,
                    step = TransactionFormStep.DETAILS,
                )
            }
            draftStore.sync(next)
            return
        }
        val next = _state.updateAndGet { it.copy(category = category, isCategoryExplicitlySelected = true) }
        draftStore.sync(next)
    }

    private fun openCategorySelection() {
        if (isEditMode || _state.value.isSaving) return
        selectionGeneration++
        val next = _state.updateAndGet {
            it.copy(
                step = TransactionFormStep.SELECT_CATEGORY,
                isDatePickerOpen = false,
                isWalletPickerOpen = false,
                isNoteSheetOpen = false,
            )
        }
        draftStore.sync(next)
    }

    private fun updateNote(note: String) {
        val cleanNote = note.take(Transaction.MAX_NOTE_LENGTH)
        val isIncome = _state.value.type == TransactionType.INCOME
        val suggestion = suggestCategoryUseCase.suggestDetailed(cleanNote, isIncome)
        val finalCategory = if (!_state.value.isCategoryExplicitlySelected) {
            suggestion?.category ?: if (isIncome) Category.DEFAULT_INCOME else Category.DEFAULT_EXPENSE
        } else {
            _state.value.category
        }
        val next = _state.updateAndGet {
            it.copy(
                note = cleanNote,
                category = finalCategory,
                suggestedCategory = suggestion?.category,
                suggestionReason = suggestion?.reason?.let { r -> CategorySuggestionUiMapper.toText(context, r) },
                errors = TransactionFormValidator.noteErrors(it.errors, note.length),
            )
        }
        draftStore.sync(next)
    }

    private fun updateDate(instant: Instant) {
        draftStore.sync(_state.updateAndGet { it.copy(occurredAt = instant) })
    }

    private fun updateWallet(walletId: Long) {
        draftStore.sync(_state.updateAndGet { it.copy(walletId = walletId, errors = it.errors - FieldError.WALLET_MISSING) })
    }

    // ── OCR image scan ────────────────────────────────────────────────────────

    private fun scanImage(uri: Uri) = persistenceDelegate.scanImage(uri = uri, isEditMode = isEditMode)

    // ── Create custom category ────────────────────────────────────────────────

    private fun createCategory(displayName: String, colorArgb: Long, iconId: String, isIncome: Boolean) {
        val cleanName = displayName.trim().replace(Regex("\\s+"), " ").take(40)
        if (cleanName.isBlank()) return
        if (_state.value.availableCategories.any { it.isIncome == isIncome && it.displayName.equals(cleanName, ignoreCase = true) }) {
            _feedback.tryEmit(UiFeedback(context.getString(R.string.feedback_category_exists), type = FeedbackType.Error))
            return
        }
        val requestGeneration = ++selectionGeneration
        viewModelScope.launch(ioDispatcher) {
            val newCategory = Category(
                id = "CUSTOM_${UUID.randomUUID()}",
                displayName = cleanName,
                colorArgb = colorArgb,
                isIncome = isIncome,
                isCustom = true,
                iconId = iconId,
            )
            pendingCreatedCategoryId = newCategory.id
            try {
                categoryRepository.addCustomCategory(newCategory)
                var applied = false
                _state.update { current ->
                    val canApply = isEditMode || (
                        selectionGeneration == requestGeneration &&
                            current.step == TransactionFormStep.SELECT_CATEGORY &&
                            (current.type == TransactionType.INCOME) == isIncome
                        )
                    if (canApply) {
                        applied = true
                        current.copy(
                            category = newCategory,
                            isCategoryExplicitlySelected = true,
                            step = TransactionFormStep.DETAILS,
                        )
                    } else {
                        current
                    }
                }
                if (applied) {
                    draftStore.sync(_state.value)
                } else if (pendingCreatedCategoryId == newCategory.id) {
                    pendingCreatedCategoryId = null
                }
            } catch (e: CancellationException) {
                if (pendingCreatedCategoryId == newCategory.id) pendingCreatedCategoryId = null
                throw e
            } catch (_: Exception) {
                if (pendingCreatedCategoryId == newCategory.id) pendingCreatedCategoryId = null
                _feedback.emit(
                    UiFeedback(context.getString(R.string.feedback_category_create_failed), type = FeedbackType.Error),
                )
            }
        }
    }

    // ── Save (Add or Edit) ────────────────────────────────────────────────────

    private fun save() {
        TransactionSaveTrace.record(TransactionSaveTrace.Step.VM_ENTERED)
        val current = _state.value
        if (current.isSaving) {
            TransactionSaveTrace.record(TransactionSaveTrace.Step.SAVING_FENCE)
            return
        }
        if (_savedTransaction.value != null) {
            TransactionSaveTrace.record(TransactionSaveTrace.Step.SAVED_FENCE)
            return
        }
        if (!isEditMode && !hasValidCategoryForSave(current)) {
            TransactionSaveTrace.record(TransactionSaveTrace.Step.CATEGORY_REJECTED)
            _feedback.tryEmit(
                UiFeedback(context.getString(R.string.transaction_validation_category), type = FeedbackType.Error),
            )
            return
        }
        if (!(current.isEditMode && current.isAutoCapture)) {
            val evaluated = CalculatorEngine.equals(current.calcState)
            commitCalcState(evaluated)
            if (evaluated.error == CalculatorError.DIVISION_BY_ZERO) {
                TransactionSaveTrace.record(TransactionSaveTrace.Step.DIVISION_REJECTED)
                _feedback.tryEmit(
                    UiFeedback(context.getString(R.string.error_division_by_zero), type = FeedbackType.Error),
                )
                return
            }
        }
        if (isEditMode) {
            persistenceDelegate.saveEdit(
                current = _state.value,
                original = originalTransaction,
                onRetrySave = ::save,
            )
        } else {
            val currentState = _state.value
            TransactionSaveTrace.record(TransactionSaveTrace.Step.DELEGATE_NEW)
            persistenceDelegate.saveNew(
                current = currentState,
                hasValidCategory = hasValidCategoryForSave(currentState),
                onRetrySave = ::save,
            )
        }
    }

    private fun defaultCategoryFor(type: TransactionType): Category =
        if (type == TransactionType.INCOME) Category.DEFAULT_INCOME else Category.DEFAULT_EXPENSE

    private fun isCategoryValidForType(
        category: Category,
        type: TransactionType,
        availableCategories: List<Category>,
        hasLoadedCategories: Boolean,
    ): Boolean =
        category.isIncome == (type == TransactionType.INCOME) &&
            (!hasLoadedCategories || availableCategories.any {
                it.id == category.id && it.isIncome == (type == TransactionType.INCOME)
            })

    private fun hasValidCategoryForSave(state: TransactionFormUiState): Boolean =
        state.step == TransactionFormStep.DETAILS &&
            state.isCategoryExplicitlySelected &&
            (state.category.id == pendingCreatedCategoryId ||
                isCategoryValidForType(state.category, state.type, state.availableCategories, state.hasLoadedCategories))
}

@Serializable
private data class PersistedCalculatorState(
    val currentOperand: String = "0",
    val leftOperand: String? = null,
    val pendingOperator: String? = null,
    val awaitingRightOperand: Boolean = false,
    val justEvaluated: Boolean = false,
)

private class TransactionFormDraftStore(
    private val handle: SavedStateHandle,
    isEditMode: Boolean,
) {
    val hasRestoredDraft: Boolean = handle.get<Boolean>(KEY_HAS_DRAFT) == true
    val pendingCategoryId: String?
    val initialState: TransactionFormUiState

    init {
        val defaultStep = if (isEditMode) TransactionFormStep.DETAILS else TransactionFormStep.SELECT_CATEGORY
        if (!hasRestoredDraft) {
            pendingCategoryId = null
            initialState = TransactionFormUiState(
                isEditMode = isEditMode,
                step = defaultStep,
                isLoading = isEditMode,
            )
        } else {
            val restoredStep = handle.get<String>(KEY_STEP)
                ?.let { name -> TransactionFormStep.entries.firstOrNull { it.name == name } }
                ?: defaultStep
            val restoredType = handle.get<String>(KEY_TYPE)
                ?.let { name -> TransactionType.entries.firstOrNull { it.name == name } }
                ?: TransactionType.EXPENSE
            val restoredAmountInput = handle.get<String>(KEY_AMOUNT_INPUT).orEmpty()
            val restoredCalc = handle.get<String>(KEY_CALC_EXPR)
                ?.let { raw ->
                    runCatching {
                        draftJson.decodeFromString(PersistedCalculatorState.serializer(), raw)
                    }.getOrNull()
                }
                ?.let { dto ->
                    CalculatorState(
                        currentOperand = dto.currentOperand,
                        leftOperand = dto.leftOperand?.let { runCatching { BigDecimal(it) }.getOrNull() },
                        pendingOperator = dto.pendingOperator?.firstOrNull(),
                        awaitingRightOperand = dto.awaitingRightOperand,
                        justEvaluated = dto.justEvaluated,
                    )
                }
                ?: CalculatorState(currentOperand = restoredAmountInput.ifBlank { "0" })
            val previewMajor = CalculatorEngine.previewMajorUnits(restoredCalc)
            val restoredAmount = if (previewMajor != null && previewMajor > 0L) Money(previewMajor * 100L) else null
            val savedCategoryId = handle.get<String>(KEY_CATEGORY_ID)
            val matchedCategory = savedCategoryId?.let { id ->
                Category.getAll().firstOrNull {
                    it.id == id && it.isIncome == (restoredType == TransactionType.INCOME)
                }
            }
            val fallbackCategory = if (restoredType == TransactionType.INCOME) {
                Category.DEFAULT_INCOME
            } else {
                Category.DEFAULT_EXPENSE
            }
            pendingCategoryId = if (savedCategoryId != null && matchedCategory == null) savedCategoryId else null
            initialState = TransactionFormUiState(
                isEditMode = isEditMode,
                step = if (isEditMode) TransactionFormStep.DETAILS else restoredStep,
                isLoading = isEditMode,
                amountInput = restoredAmountInput,
                amount = restoredAmount,
                calcState = restoredCalc,
                type = restoredType,
                category = matchedCategory ?: fallbackCategory,
                isCategoryExplicitlySelected = handle.get<Boolean>(KEY_CATEGORY_SELECTED) ?: isEditMode,
                note = handle.get<String>(KEY_NOTE).orEmpty(),
                walletId = handle.get<Long>(KEY_WALLET_ID),
                occurredAt = handle.get<Long>(KEY_OCCURRED_AT)
                    ?.let(Instant::fromEpochMilliseconds)
                    ?: Clock.System.now(),
            )
        }
    }

    fun sync(state: TransactionFormUiState?) {
        if (state == null) {
            ALL_KEYS.forEach { key -> handle.remove<Any>(key) }
            return
        }
        val calcDto = PersistedCalculatorState(
            currentOperand = state.calcState.currentOperand,
            leftOperand = state.calcState.leftOperand?.toPlainString(),
            pendingOperator = state.calcState.pendingOperator?.toString(),
            awaitingRightOperand = state.calcState.awaitingRightOperand,
            justEvaluated = state.calcState.justEvaluated,
        )
        handle[KEY_HAS_DRAFT] = true
        handle[KEY_STEP] = state.step.name
        handle[KEY_AMOUNT_INPUT] = state.amountInput
        handle[KEY_CALC_EXPR] = draftJson.encodeToString(PersistedCalculatorState.serializer(), calcDto)
        handle[KEY_TYPE] = state.type.name
        handle[KEY_CATEGORY_ID] = state.category.id
        handle[KEY_CATEGORY_SELECTED] = state.isCategoryExplicitlySelected
        handle[KEY_NOTE] = state.note
        handle[KEY_WALLET_ID] = state.walletId
        handle[KEY_OCCURRED_AT] = state.occurredAt.toEpochMilliseconds()
    }

    private companion object {
        val draftJson = Json { ignoreUnknownKeys = true }

        const val KEY_HAS_DRAFT = "tx_form_has_draft"
        const val KEY_STEP = "tx_form_step"
        const val KEY_AMOUNT_INPUT = "tx_form_amount_input"
        const val KEY_CALC_EXPR = "tx_form_calc_expression"
        const val KEY_TYPE = "tx_form_type"
        const val KEY_CATEGORY_ID = "tx_form_category_id"
        const val KEY_CATEGORY_SELECTED = "tx_form_category_selected"
        const val KEY_NOTE = "tx_form_note"
        const val KEY_WALLET_ID = "tx_form_wallet_id"
        const val KEY_OCCURRED_AT = "tx_form_occurred_at_epoch_ms"

        val ALL_KEYS = listOf(
            KEY_HAS_DRAFT,
            KEY_STEP,
            KEY_AMOUNT_INPUT,
            KEY_CALC_EXPR,
            KEY_TYPE,
            KEY_CATEGORY_ID,
            KEY_CATEGORY_SELECTED,
            KEY_NOTE,
            KEY_WALLET_ID,
            KEY_OCCURRED_AT,
        )
    }
}

