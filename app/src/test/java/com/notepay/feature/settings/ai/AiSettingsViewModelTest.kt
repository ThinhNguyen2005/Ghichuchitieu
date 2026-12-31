package com.notepay.feature.settings.ai

import com.google.common.truth.Truth.assertThat
import com.notepay.MainDispatcherRule
import com.notepay.ai.CloudGeminiAdvisor
import com.notepay.ai.GeminiNanoBudgetAdvisor
import com.notepay.data.datastore.AiSettingsDataStore
import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.coJustRun
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AiSettingsViewModelTest {
    @get:Rule val dispatcher = MainDispatcherRule()

    @Test
    fun lateConnectionResultCannotOverwriteReopenedEditorOrExposeProviderBody() = runTest {
        val cloud = mockk<CloudGeminiAdvisor>()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        coEvery { cloud.testConnection("synthetic-old") } coAnswers {
            started.complete(Unit)
            try {
                withContext(NonCancellable) { release.await() }
                Result.failure(IllegalStateException("synthetic-provider-secret"))
            } finally {
                finished.complete(Unit)
            }
        }
        coEvery { cloud.testConnection("synthetic-new") } returns Result.success("synthetic-provider-secret")
        val vm = viewModel(cloud)
        try {
            vm.testApiKey("synthetic-old")
            started.await()
            assertThat(vm.testState.value).isEqualTo(ApiKeyTestState.Testing)
            vm.resetTestState()
            assertThat(vm.testState.value).isEqualTo(ApiKeyTestState.Idle)
            vm.testApiKey("synthetic-new")
            assertThat(vm.testState.value).isEqualTo(ApiKeyTestState.Success)
            release.complete(Unit)
            finished.await()
            runCurrent()
            assertThat(vm.testState.value).isEqualTo(ApiKeyTestState.Success)
            assertThat(vm.testState.value.toString()).doesNotContain("synthetic-provider-secret")
            assertThat(AiSettingsUiState(apiKey = "synthetic-key").toString()).doesNotContain("synthetic-key")
        } finally {
            release.complete(Unit)
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun editingOrClearingImmediatelyCancelsPriorCredentialTest() = runTest {
        val cloud = mockk<CloudGeminiAdvisor>()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        coEvery { cloud.testConnection("synthetic-old") } coAnswers {
            started.complete(Unit)
            try {
                withContext(NonCancellable) { release.await() }
                Result.success("synthetic-stale-success")
            } finally {
                finished.complete(Unit)
            }
        }
        val vm = viewModel(cloud)
        try {
            vm.testApiKey("synthetic-old")
            started.await()
            vm.setApiKey("")
            assertThat(vm.testState.value).isEqualTo(ApiKeyTestState.Idle)
            assertThat(vm.apiKeySaveState.value).isEqualTo(ApiKeySaveState.Cleared)
            release.complete(Unit)
            finished.await()
            runCurrent()
            assertThat(vm.testState.value).isEqualTo(ApiKeyTestState.Idle)
            vm.testApiKey("")
            assertThat(vm.testState.value).isEqualTo(ApiKeyTestState.Failure(isEmpty = true))
        } finally {
            release.complete(Unit)
            vm.viewModelScope.cancel()
        }
    }

    private fun viewModel(cloud: CloudGeminiAdvisor): AiSettingsViewModel {
        val settings = mockk<AiSettingsDataStore> {
            every { geminiApiKey } returns flowOf(null)
            every { cloudAiEnabled } returns flowOf(false)
            every { cloudModelName } returns flowOf(AiSettingsDataStore.DEFAULT_MODEL)
            every { smartReceiptAiEnabled } returns flowOf(false)
            coJustRun { setGeminiApiKey(any()) }
        }
        return AiSettingsViewModel(settings, cloud, mockk<GeminiNanoBudgetAdvisor>())
    }
}
