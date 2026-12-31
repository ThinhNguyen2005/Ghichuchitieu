package com.notepay.feature.settings.ai

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.notepay.ai.CloudGeminiAdvisor
import com.notepay.ai.GeminiNanoBudgetAdvisor
import com.notepay.data.datastore.AiSettingsDataStore
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import javax.inject.Inject

sealed interface ApiKeyTestState {
    data object Idle : ApiKeyTestState
    data object Testing : ApiKeyTestState
    data object Success : ApiKeyTestState
    data class Failure(val isEmpty: Boolean = false) : ApiKeyTestState
}

sealed interface ApiKeySaveState {
    data object Idle : ApiKeySaveState
    data object Saving : ApiKeySaveState
    data object Saved : ApiKeySaveState
    data object Cleared : ApiKeySaveState
    data object Failure : ApiKeySaveState
}

@Immutable
data class AiSettingsUiState(
    val apiKey: String? = null,
    val cloudAiEnabled: Boolean = false,
    val cloudModelName: String = AiSettingsDataStore.DEFAULT_MODEL,
    val availableModels: List<String> = AiSettingsDataStore.AVAILABLE_MODELS,
    val smartReceiptAiEnabled: Boolean = false,
    val isGeminiNanoAvailable: Boolean = false,
) {
    // The raw credential must not appear if this state is accidentally logged.
    override fun toString(): String = "AiSettingsUiState(configured=${!apiKey.isNullOrBlank()}, cloudAiEnabled=$cloudAiEnabled)"
}

@HiltViewModel
class AiSettingsViewModel @Inject constructor(
    private val aiSettingsDataStore: AiSettingsDataStore,
    private val cloudGeminiAdvisor: CloudGeminiAdvisor,
    private val geminiNanoAdvisor: GeminiNanoBudgetAdvisor,
) : ViewModel() {

    private val _testState = MutableStateFlow<ApiKeyTestState>(ApiKeyTestState.Idle)
    val testState: StateFlow<ApiKeyTestState> = _testState.asStateFlow()
    private val _apiKeySaveState = MutableStateFlow<ApiKeySaveState>(ApiKeySaveState.Idle)
    val apiKeySaveState: StateFlow<ApiKeySaveState> = _apiKeySaveState.asStateFlow()
    private var apiKeySaveRequest = 0L
    private var apiKeyTestJob: Job? = null

    private val isGeminiNanoAvailableFlow = flow {
        emit(geminiNanoAdvisor.isGeminiNanoAvailable())
    }

    val uiState: StateFlow<AiSettingsUiState> = combine(
        aiSettingsDataStore.geminiApiKey,
        aiSettingsDataStore.cloudAiEnabled,
        aiSettingsDataStore.cloudModelName,
        aiSettingsDataStore.smartReceiptAiEnabled,
        isGeminiNanoAvailableFlow,
    ) { key, cloudEnabled, model, smartReceipt, nanoAvailable ->
        AiSettingsUiState(
            apiKey = key,
            cloudAiEnabled = cloudEnabled,
            cloudModelName = model,
            smartReceiptAiEnabled = smartReceipt,
            isGeminiNanoAvailable = nanoAvailable,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = AiSettingsUiState(),
    )

    fun setApiKey(key: String?) {
        resetTestState()
        val request = ++apiKeySaveRequest
        _apiKeySaveState.value = ApiKeySaveState.Saving
        viewModelScope.launch {
            try {
                aiSettingsDataStore.setGeminiApiKey(key)
                if (request == apiKeySaveRequest) {
                    _apiKeySaveState.value = if (key.isNullOrBlank()) ApiKeySaveState.Cleared
                    else ApiKeySaveState.Saved
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (request == apiKeySaveRequest) {
                    _apiKeySaveState.value = ApiKeySaveState.Failure
                }
            }
        }
    }

    fun resetApiKeySaveState() {
        _apiKeySaveState.value = ApiKeySaveState.Idle
    }

    fun setCloudAiEnabled(enabled: Boolean) {
        viewModelScope.launch {
            aiSettingsDataStore.setCloudAiEnabled(enabled)
        }
    }

    fun setCloudModelName(model: String) {
        viewModelScope.launch {
            aiSettingsDataStore.setCloudModelName(model)
        }
    }

    fun setSmartReceiptAiEnabled(enabled: Boolean) {
        viewModelScope.launch {
            aiSettingsDataStore.setSmartReceiptAiEnabled(enabled)
        }
    }

    fun testApiKey(key: String) {
        resetTestState()
        if (key.isBlank()) {
            _testState.value = ApiKeyTestState.Failure(isEmpty = true)
            return
        }
        _testState.value = ApiKeyTestState.Testing
        apiKeyTestJob = viewModelScope.launch {
            val passed = try {
                cloudGeminiAdvisor.testConnection(key).isSuccess
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            ensureActive()
            // Never keep provider response bodies or exception messages in editor state.
            _testState.value = if (passed) ApiKeyTestState.Success else ApiKeyTestState.Failure()
        }
    }

    fun resetTestState() {
        apiKeyTestJob?.cancel()
        apiKeyTestJob = null
        _testState.value = ApiKeyTestState.Idle
    }
}
