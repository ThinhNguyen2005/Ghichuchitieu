package com.notepay.feature.transaction.natural

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.notepay.R
import com.notepay.ai.HybridNaturalTransactionParser
import com.notepay.core.designsystem.feedback.FeedbackDuration
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.core.platform.speech.VoiceTranscriptMerger
import com.notepay.di.IoDispatcher
import com.notepay.domain.model.Category
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.model.Wallet
import com.notepay.domain.money.Money
import com.notepay.domain.natural.NaturalFallbackNotice
import com.notepay.domain.natural.NaturalParseResult
import com.notepay.domain.natural.NaturalParseSource
import com.notepay.domain.natural.NaturalTransactionDraft
import com.notepay.domain.repository.CategoryRepository
import com.notepay.domain.repository.WalletRepository
import com.notepay.domain.shared.SharedWalletPermissionGuard
import com.notepay.domain.usecase.AddTransactionUseCase
import com.notepay.domain.usecase.SuggestCategoryUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import javax.inject.Inject
import kotlin.time.Clock

@Immutable
data class NaturalEntryUiState(
    val rawInput: String = "",
    val drafts: List<NaturalTransactionDraft> = emptyList(),
    val needsAiFallback: Boolean = false,
    val source: NaturalParseSource = NaturalParseSource.ON_DEVICE,
    val isAiLoading: Boolean = false,
    val isAiAvailable: Boolean = false,
    val showAiFallbackNotice: Boolean = false,
    val isSavingBatch: Boolean = false,
    val selectedWalletId: Long? = null,
    val availableWallets: List<Wallet> = emptyList(),
    val availableCategories: List<Category> = Category.getAll(),
) {
    val selectedWallet: Wallet?
        get() = availableWallets.firstOrNull { it.id == selectedWalletId }
            ?: availableWallets.firstOrNull()
}

@HiltViewModel
@Suppress("LongParameterList")
class NaturalEntryViewModel @Inject constructor(
    private val addTransactionUseCase: AddTransactionUseCase,
    private val walletRepository: WalletRepository,
    private val categoryRepository: CategoryRepository,
    private val suggestCategoryUseCase: SuggestCategoryUseCase,
    private val hybridNaturalParser: HybridNaturalTransactionParser,
    @param:ApplicationContext private val context: Context,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    internal constructor(
        addTransactionUseCase: AddTransactionUseCase,
        walletRepository: WalletRepository,
        categoryRepository: CategoryRepository,
        suggestCategoryUseCase: SuggestCategoryUseCase,
        hybridNaturalParser: HybridNaturalTransactionParser,
        context: Context,
        ioDispatcher: CoroutineDispatcher,
    ) : this(
        addTransactionUseCase = addTransactionUseCase,
        walletRepository = walletRepository,
        categoryRepository = categoryRepository,
        suggestCategoryUseCase = suggestCategoryUseCase,
        hybridNaturalParser = hybridNaturalParser,
        context = context,
        ioDispatcher = ioDispatcher,
        savedStateHandle = SavedStateHandle(),
    )

    private val draftStore = NaturalEntryDraftStore(savedStateHandle)
    private val _state = MutableStateFlow(draftStore.initialState)
    val state = _state.asStateFlow()

    private val _feedback = MutableSharedFlow<UiFeedback>(extraBufferCapacity = 1)
    val feedback = _feedback.asSharedFlow()


    private var voiceBaseInput: String? = null

    init {
        observeWallets()
        observeCategories()
        observeAiAvailability()
    }

    fun onVoiceSessionStarted() {
        voiceBaseInput = _state.value.rawInput
    }

    fun onVoicePartialTranscript(partial: String) {
        val base = voiceBaseInput ?: _state.value.rawInput
        val merged = VoiceTranscriptMerger.merge(
            baseText = base,
            spokenSegment = partial,
            maxLength = MAX_NATURAL_INPUT_LENGTH,
        )
        onInputChanged(merged)
    }

    fun onVoiceFinalTranscript(finalText: String) {
        val base = voiceBaseInput ?: _state.value.rawInput
        val merged = VoiceTranscriptMerger.merge(
            baseText = base,
            spokenSegment = finalText,
            maxLength = MAX_NATURAL_INPUT_LENGTH,
        )
        voiceBaseInput = null
        onInputChanged(merged)
    }

    fun onVoiceSessionEnded() {
        voiceBaseInput = null
    }

    fun onInputChanged(input: String) {
        val capped = input.take(MAX_NATURAL_INPUT_LENGTH)
        val parsed = hybridNaturalParser.parseOnDevice(capped)
        val next = _state.updateAndGet {
            it.copy(
                rawInput = capped,
                drafts = parsed.drafts,
                needsAiFallback = parsed.needsAiFallback,
                source = NaturalParseSource.ON_DEVICE,
                showAiFallbackNotice = false,
            )
        }
        draftStore.sync(next)
    }

    fun onWalletSelected(walletId: Long) {
        val next = _state.updateAndGet { it.copy(selectedWalletId = walletId) }
        draftStore.sync(next)
    }

    fun onAnalyzeWithAi() {
        val current = _state.value
        val inputSnapshot = current.rawInput.trim()
        if (inputSnapshot.isBlank() || current.isAiLoading || !current.isAiAvailable) return

        val tier1Snapshot = NaturalParseResult(
            drafts = current.drafts,
            confidence = 0.4f,
            needsAiFallback = current.needsAiFallback,
            source = NaturalParseSource.ON_DEVICE,
        )
        _state.update { it.copy(isAiLoading = true, showAiFallbackNotice = false) }
        viewModelScope.launch(ioDispatcher) {
            try {
                val aiResult = hybridNaturalParser.parseWithAi(inputSnapshot, tier1Snapshot, forceAi = true)
                val updatedState = _state.updateAndGet { state ->
                    if (state.rawInput.trim() != inputSnapshot) {
                        state.copy(isAiLoading = false)
                    } else {
                        val fallbackWarning =
                            aiResult.fallbackNotice == NaturalFallbackNotice.AI_UNAVAILABLE ||
                                aiResult.fallbackNotice == NaturalFallbackNotice.AI_QUOTA_OR_KEY_ERROR
                        state.copy(
                            drafts = aiResult.drafts,
                            needsAiFallback = aiResult.needsAiFallback,
                            source = aiResult.source,
                            isAiLoading = false,
                            showAiFallbackNotice = fallbackWarning,
                        )
                    }
                }
                if (updatedState.rawInput.trim() == inputSnapshot) {
                    draftStore.sync(updatedState)
                    when (aiResult.fallbackNotice) {
                        NaturalFallbackNotice.AI_QUOTA_OR_KEY_ERROR -> {
                            _feedback.emit(
                                UiFeedback(
                                    message = context.getString(R.string.ocr_ai_quota_or_key_error),
                                    type = FeedbackType.Warning,
                                    actionLabel = context.getString(R.string.action_open_ai_settings),
                                    duration = FeedbackDuration.Long,
                                ),
                            )
                        }
                        NaturalFallbackNotice.AI_UNAVAILABLE -> {
                            _feedback.emit(
                                UiFeedback(
                                    message = context.getString(R.string.natural_entry_ai_fallback_warning),
                                    type = FeedbackType.Warning,
                                ),
                            )
                        }
                        NaturalFallbackNotice.NONE -> Unit
                    }
                }
            } catch (cancelled: CancellationException) {
                _state.update { it.copy(isAiLoading = false) }
                throw cancelled
            }
        }
    }

    fun onUpdateDraft(updated: NaturalTransactionDraft) {
        val next = _state.updateAndGet { state ->
            state.copy(
                drafts = state.drafts.map { if (it.id == updated.id) updated else it },
            )
        }
        draftStore.sync(next)
    }

    fun onRemoveDraft(draftId: String) {
        val next = _state.updateAndGet { state ->
            state.copy(drafts = state.drafts.filterNot { it.id == draftId })
        }
        draftStore.sync(next)
    }

    fun onSaveAllDrafts() {
        val current = _state.value
        if (current.isSavingBatch) return
        val drafts = current.drafts.filter { it.amountVnd in 1..Money.MAX_MAJOR_UNITS }
        val wallet = current.selectedWallet
        if (wallet == null) {
            _feedback.tryEmit(UiFeedback(context.getString(R.string.transaction_validation_wallet), type = FeedbackType.Error))
            return
        }
        if (!SharedWalletPermissionGuard.canAddTransaction(wallet)) {
            _feedback.tryEmit(UiFeedback(context.getString(R.string.shared_wallet_viewer_cannot_write), type = FeedbackType.Error))
            return
        }
        if (drafts.isEmpty()) return

        _state.update { it.copy(isSavingBatch = true) }
        viewModelScope.launch(ioDispatcher) {
            try {
                val (savedCount, failedCount) = persistDrafts(drafts, wallet.id)
                if (failedCount == 0 && savedCount > 0) {
                    val isShared = wallet.isShared
                    reset()
                    val savedMessage = if (isShared) {
                        context.getString(R.string.feedback_transaction_pending_sync)
                    } else {
                        context.resources.getQuantityString(
                            R.plurals.natural_entry_saved_batch,
                            savedCount,
                            savedCount,
                        )
                    }
                    _feedback.emit(
                        UiFeedback(
                            message = savedMessage,
                            type = if (isShared) FeedbackType.Pending else FeedbackType.Success,
                        ),
                    )
                } else {
                    _state.update { it.copy(isSavingBatch = false) }
                    _feedback.emit(
                        UiFeedback(context.getString(R.string.natural_entry_partial_error), type = FeedbackType.Error),
                    )
                }
            } catch (cancelled: CancellationException) {
                _state.update { it.copy(isSavingBatch = false) }
                throw cancelled
            }
        }
    }

    fun reset() {
        voiceBaseInput = null
        draftStore.clearDrafts()
        _state.update {
            it.copy(
                rawInput = "",
                drafts = emptyList(),
                needsAiFallback = false,
                source = NaturalParseSource.ON_DEVICE,
                isAiLoading = false,
                showAiFallbackNotice = false,
                isSavingBatch = false,
            )
        }
    }

    private suspend fun persistDrafts(
        drafts: List<NaturalTransactionDraft>,
        walletId: Long,
    ): Pair<Int, Int> {
        val zone = TimeZone.currentSystemDefault()
        val nowTime = Clock.System.now().toLocalDateTime(zone).time
        var savedCount = 0
        var failedCount = 0
        for (draft in drafts) {
            val occurredAt = LocalDateTime(
                date = draft.date,
                time = LocalTime(nowTime.hour, nowTime.minute, nowTime.second, nowTime.nanosecond),
            ).toInstant(zone)
            val tx = Transaction(
                amount = Money.fromMajorUnit(draft.amountVnd),
                type = draft.type,
                category = draft.category,
                note = draft.note.trim().take(Transaction.MAX_NOTE_LENGTH),
                occurredAt = occurredAt,
                walletId = walletId,
            )
            val res = addTransactionUseCase(tx)
            if (res.isSuccess) {
                savedCount++
                suggestCategoryUseCase.learn(
                    note = tx.note,
                    categoryId = tx.category.id,
                    isIncome = tx.type == TransactionType.INCOME,
                )
            } else {
                failedCount++
            }
        }
        return savedCount to failedCount
    }

    private fun observeWallets() {
        viewModelScope.launch(ioDispatcher) {
            combine(
                walletRepository.observeAll(),
                walletRepository.observeActive(),
            ) { allWallets, activeWallet ->
                val nonArchived = allWallets.filterNot { it.isArchived }
                val writable = nonArchived.filter { SharedWalletPermissionGuard.canAddTransaction(it) }
                val exposedWallets = writable.ifEmpty { nonArchived }
                val preferredActive = activeWallet?.takeIf { candidate ->
                    exposedWallets.any { it.id == candidate.id }
                }
                exposedWallets to preferredActive?.id
            }.collect { (wallets, activeId) ->
                _state.update { current ->
                    val currentStillExists = current.selectedWalletId != null &&
                        wallets.any { it.id == current.selectedWalletId }
                    val resolvedWalletId = if (currentStillExists) {
                        current.selectedWalletId
                    } else {
                        activeId ?: wallets.firstOrNull()?.id
                    }
                    current.copy(
                        availableWallets = wallets,
                        selectedWalletId = resolvedWalletId,
                    )
                }
            }
        }
    }

    private fun observeCategories() {
        viewModelScope.launch(ioDispatcher) {
            suggestCategoryUseCase.warmUp()
            categoryRepository.observeCategories().collect { list ->
                _state.update { it.copy(availableCategories = list) }
            }
        }
    }

    private fun observeAiAvailability() {
        viewModelScope.launch(ioDispatcher) {
            hybridNaturalParser.isAiConfiguredFlow.collect { available ->
                _state.update { it.copy(isAiAvailable = available) }
            }
        }
    }

    private companion object {
        const val MAX_NATURAL_INPUT_LENGTH = 500
    }
}

@Serializable
private data class PersistedNaturalDraft(
    val id: String,
    val amountVnd: Long,
    val type: String,
    val categoryId: String,
    val categoryName: String = "",
    val categoryColorArgb: Long = 0L,
    val categoryIsIncome: Boolean = false,
    val categoryIsCustom: Boolean = false,
    val categoryIconId: String = "category_other",
    val note: String,
    val dateIso: String,
    val confidence: Float,
)

private class NaturalEntryDraftStore(
    private val handle: SavedStateHandle,
) {
    val initialState: NaturalEntryUiState = run {
        val rawInput = handle.get<String>(KEY_RAW_INPUT).orEmpty()
        val encodedDrafts = handle.get<String>(KEY_DRAFTS_JSON)
        val restoredDrafts = if (encodedDrafts.isNullOrBlank()) {
            emptyList()
        } else {
            runCatching {
                draftJson.decodeFromString(draftListSerializer, encodedDrafts)
                    .mapNotNull { dto ->
                        val txType = TransactionType.entries.firstOrNull { it.name == dto.type }
                            ?: return@mapNotNull null
                        val parsedDate = runCatching { LocalDate.parse(dto.dateIso) }.getOrNull()
                            ?: return@mapNotNull null
                        val category = Category.getAll().firstOrNull { it.id == dto.categoryId }
                            ?: if (dto.categoryIsCustom && dto.categoryName.isNotBlank()) {
                                Category(
                                    id = dto.categoryId,
                                    displayName = dto.categoryName,
                                    colorArgb = dto.categoryColorArgb,
                                    isIncome = dto.categoryIsIncome,
                                    isCustom = true,
                                    iconId = dto.categoryIconId,
                                )
                            } else {
                                if (txType == TransactionType.INCOME) Category.DEFAULT_INCOME else Category.DEFAULT_EXPENSE
                            }
                        NaturalTransactionDraft(
                            id = dto.id,
                            amountVnd = dto.amountVnd,
                            type = txType,
                            category = category,
                            note = dto.note,
                            date = parsedDate,
                            confidence = dto.confidence,
                        )
                    }
            }.getOrDefault(emptyList())
        }
        val restoredSource = handle.get<String>(KEY_PARSE_SOURCE)
            ?.let { name -> NaturalParseSource.entries.firstOrNull { it.name == name } }
            ?: NaturalParseSource.ON_DEVICE
        NaturalEntryUiState(
            rawInput = rawInput,
            drafts = restoredDrafts,
            needsAiFallback = handle.get<Boolean>(KEY_NEEDS_AI_FALLBACK) ?: false,
            source = restoredSource,
            selectedWalletId = handle.get<Long>(KEY_SELECTED_WALLET_ID),
        )
    }

    fun sync(state: NaturalEntryUiState) {
        handle[KEY_RAW_INPUT] = state.rawInput
        handle[KEY_NEEDS_AI_FALLBACK] = state.needsAiFallback
        handle[KEY_PARSE_SOURCE] = state.source.name
        handle[KEY_SELECTED_WALLET_ID] = state.selectedWalletId

        val dtos = state.drafts.take(MAX_PERSISTED_DRAFTS).map { draft ->
            PersistedNaturalDraft(
                id = draft.id,
                amountVnd = draft.amountVnd,
                type = draft.type.name,
                categoryId = draft.category.id,
                categoryName = if (draft.category.isCustom) draft.category.displayName else "",
                categoryColorArgb = if (draft.category.isCustom) draft.category.colorArgb else 0L,
                categoryIsIncome = draft.category.isIncome,
                categoryIsCustom = draft.category.isCustom,
                categoryIconId = if (draft.category.isCustom) draft.category.iconId else "category_other",
                note = draft.note,
                dateIso = draft.date.toString(),
                confidence = draft.confidence,
            )
        }
        val encoded = runCatching { draftJson.encodeToString(draftListSerializer, dtos) }.getOrDefault("")
        if (encoded.length <= MAX_DRAFTS_JSON_CHARS) {
            handle[KEY_DRAFTS_JSON] = encoded
        } else {
            handle.remove<String>(KEY_DRAFTS_JSON)
        }
    }

    fun clearDrafts() {
        handle.remove<String>(KEY_RAW_INPUT)
        handle.remove<String>(KEY_DRAFTS_JSON)
        handle.remove<Boolean>(KEY_NEEDS_AI_FALLBACK)
        handle.remove<String>(KEY_PARSE_SOURCE)
    }

    private companion object {
        val draftJson = Json { ignoreUnknownKeys = true }
        val draftListSerializer = ListSerializer(PersistedNaturalDraft.serializer())

        const val MAX_PERSISTED_DRAFTS = 30
        const val MAX_DRAFTS_JSON_CHARS = 16_384

        const val KEY_RAW_INPUT = "natural_entry_raw_input"
        const val KEY_DRAFTS_JSON = "natural_entry_drafts_json"
        const val KEY_NEEDS_AI_FALLBACK = "natural_entry_needs_ai_fallback"
        const val KEY_PARSE_SOURCE = "natural_entry_parse_source"
        const val KEY_SELECTED_WALLET_ID = "natural_entry_selected_wallet_id"
    }
}
