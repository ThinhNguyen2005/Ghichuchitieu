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
import kotlinx.coroutines.launch
import javax.inject.Inject

sealed interface ApiKeyTestState {
    data object Idle : ApiKeyTestState
    data object Testing : ApiKeyTestState
    data class Success(val message: String) : ApiKeyTestState
    data class Failure(val error: String) : ApiKeyTestState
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
)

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
        val request = ++apiKeySaveRequest
        _apiKeySaveState.value = ApiKeySaveState.Saving
        viewModelScope.launch {
            try {
                aiSettingsDataStore.setGeminiApiKey(key)
                if (request == apiKeySaveRequest) {
                    _testState.value = ApiKeyTestState.Idle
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
        if (key.isBlank()) {
            _testState.value = ApiKeyTestState.Failure("empty")
            return
        }
        viewModelScope.launch {
            _testState.value = ApiKeyTestState.Testing
            val result = cloudGeminiAdvisor.testConnection(key)
            result.fold(
                onSuccess = { msg ->
                    _testState.value = ApiKeyTestState.Success(msg)
                },
                onFailure = { err ->
                    _testState.value = ApiKeyTestState.Failure(err.message ?: "")
                }
            )
        }
    }

    fun resetTestState() {
        _testState.value = ApiKeyTestState.Idle
    }
}
