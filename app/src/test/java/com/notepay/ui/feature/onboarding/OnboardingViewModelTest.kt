package com.notepay.ui.feature.onboarding

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import com.google.common.truth.Truth.assertThat
import com.notepay.MainDispatcherRule
import com.notepay.data.datastore.AppSettingsDataStore
import com.notepay.data.remote.CurrencyRateRepository
import com.notepay.domain.model.Wallet
import com.notepay.domain.repository.WalletRepository
import com.notepay.feature.onboarding.OnboardingAction
import com.notepay.feature.onboarding.OnboardingStep
import com.notepay.feature.onboarding.OnboardingViewModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OnboardingViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private fun createViewModel(
        savedStateHandle: SavedStateHandle = SavedStateHandle(),
        walletRepository: WalletRepository = mockk(relaxed = true) {
            every { observeActive() } returns flowOf(Wallet.default())
        },
        appSettingsDataStore: AppSettingsDataStore = mockk(relaxed = true) {
            every { currencyCode } returns flowOf("VND")
            every { appLanguage } returns flowOf("system")
            every { dailyReminderEnabled } returns flowOf(true)
            every { reminderHour } returns flowOf(20)
            every { reminderMinute } returns flowOf(30)
        },
        currencyRateRepository: CurrencyRateRepository = mockk(relaxed = true),
        context: Context = mockk(relaxed = true),
    ): OnboardingViewModel = OnboardingViewModel(
        walletRepository = walletRepository,
        appSettingsDataStore = appSettingsDataStore,
        currencyRateRepository = currencyRateRepository,
        context = context,
        savedStateHandle = savedStateHandle,
    )

    @Test
    fun `skip completes even when wallet name is cleared to blank`() = runTest {
        val walletRepository = mockk<WalletRepository>(relaxed = true) {
            every { observeActive() } returns flowOf(Wallet.default())
        }
        val appSettings = mockk<AppSettingsDataStore>(relaxed = true) {
            every { currencyCode } returns flowOf("VND")
            every { appLanguage } returns flowOf("system")
            every { dailyReminderEnabled } returns flowOf(true)
            every { reminderHour } returns flowOf(20)
            every { reminderMinute } returns flowOf(30)
        }
        val handle = SavedStateHandle()
        val vm = createViewModel(
            savedStateHandle = handle,
            walletRepository = walletRepository,
            appSettingsDataStore = appSettings,
        )
        advanceUntilIdle()

        vm.onAction(OnboardingAction.NavigateToStep(OnboardingStep.WALLET))
        vm.onAction(OnboardingAction.UpdateWalletName(""))
        assertThat(vm.uiState.value.walletName).isEmpty()

        vm.onAction(OnboardingAction.Skip)
        advanceUntilIdle()

        assertThat(vm.uiState.value.isCompleted).isTrue()
        assertThat(vm.uiState.value.isSaving).isFalse()
        assertThat(vm.uiState.value.saveError).isFalse()
        coVerify(exactly = 1) { appSettings.setHasSeenWelcome(true) }
        coVerify(exactly = 0) { walletRepository.upsert(any()) }

        // Draft keys cleared after completion
        val freshVm = createViewModel(
            savedStateHandle = handle,
            walletRepository = walletRepository,
            appSettingsDataStore = appSettings,
        )
        advanceUntilIdle()
        assertThat(freshVm.uiState.value.currentStep).isEqualTo(OnboardingStep.CURRENCY)
    }

    @Test
    fun `skip ignores double tap while saving`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val appSettings = mockk<AppSettingsDataStore>(relaxed = true) {
            every { currencyCode } returns flowOf("VND")
            every { appLanguage } returns flowOf("system")
            every { dailyReminderEnabled } returns flowOf(true)
            every { reminderHour } returns flowOf(20)
            every { reminderMinute } returns flowOf(30)
            coEvery { setHasSeenWelcome(true) } coAnswers { gate.await() }
        }
        val vm = createViewModel(appSettingsDataStore = appSettings)
        advanceUntilIdle()

        vm.onAction(OnboardingAction.Skip)
        assertThat(vm.uiState.value.isSaving).isTrue()

        vm.onAction(OnboardingAction.Skip)
        coVerify(exactly = 1) { appSettings.setHasSeenWelcome(true) }

        gate.complete(Unit)
        advanceUntilIdle()
        assertThat(vm.uiState.value.isCompleted).isTrue()
        assertThat(vm.uiState.value.isSaving).isFalse()
    }

    @Test
    fun `recreating viewModel with same SavedStateHandle restores step and user choices without hydrate clobber`() = runTest {
        val handle = SavedStateHandle()
        val firstVm = createViewModel(savedStateHandle = handle)
        advanceUntilIdle()

        firstVm.onAction(OnboardingAction.SelectCurrency("USD"))
        firstVm.onAction(OnboardingAction.SelectLanguage("en"))
        firstVm.onAction(OnboardingAction.NavigateToStep(OnboardingStep.WALLET))
        firstVm.onAction(OnboardingAction.UpdateWalletName("Travel Wallet"))
        firstVm.onAction(OnboardingAction.SelectWalletIcon(Wallet.ICON_BANK))
        firstVm.onAction(OnboardingAction.NavigateToStep(OnboardingStep.REMINDER))
        firstVm.onAction(OnboardingAction.ToggleReminder(false))
        firstVm.onAction(OnboardingAction.UpdateReminderTime(hour = 21, minute = 45))
        advanceUntilIdle()

        // Simulate Process Death: recreate with same SavedStateHandle while DataStore/DB still return defaults
        val restoredVm = createViewModel(savedStateHandle = handle)
        advanceUntilIdle()

        val state = restoredVm.uiState.value
        assertThat(state.currentStep).isEqualTo(OnboardingStep.REMINDER)
        assertThat(state.currencyCode).isEqualTo("USD")
        assertThat(state.languageCode).isEqualTo("en")
        assertThat(state.walletName).isEqualTo("Travel Wallet")
        assertThat(state.walletIconKey).isEqualTo(Wallet.ICON_BANK)
        assertThat(state.reminderEnabled).isFalse()
        assertThat(state.reminderHour).isEqualTo(21)
        assertThat(state.reminderMinute).isEqualTo(45)
    }
}
