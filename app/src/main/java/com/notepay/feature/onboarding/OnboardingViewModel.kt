package com.notepay.feature.onboarding

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.notepay.data.local.LedgerAuthority
import com.notepay.data.local.LedgerUiOrigin
import com.notepay.core.designsystem.formatter.MoneyFormatter
import com.notepay.core.platform.LocaleHelper
import com.notepay.data.datastore.AppSettingsDataStore
import com.notepay.data.remote.CurrencyRateRepository
import com.notepay.domain.model.CurrencyConverter
import com.notepay.domain.model.Wallet
import com.notepay.domain.repository.WalletRepository
import com.notepay.worker.ReminderScheduler
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

/**
 * Onboarding 3 bước: tiền tệ & ngôn ngữ → ví → nhắc nhở.
 */
@HiltViewModel
class OnboardingViewModel @Inject constructor(
    private val walletRepository: WalletRepository,
    private val appSettingsDataStore: AppSettingsDataStore,
    private val currencyRateRepository: CurrencyRateRepository,
    @param:ApplicationContext private val context: Context,
    private val savedStateHandle: SavedStateHandle,
    authority: LedgerAuthority? = null,
) : ViewModel() {

    internal constructor(
        walletRepository: WalletRepository,
        appSettingsDataStore: AppSettingsDataStore,
        currencyRateRepository: CurrencyRateRepository,
        context: Context,
    ) : this(
        walletRepository = walletRepository,
        appSettingsDataStore = appSettingsDataStore,
        currencyRateRepository = currencyRateRepository,
        context = context,
        savedStateHandle = SavedStateHandle(),
    )

    private val ledgerOrigin = LedgerUiOrigin(authority, savedStateHandle)
    private val _uiState = MutableStateFlow(restoreDraftState())
    val uiState: StateFlow<OnboardingUiState> = _uiState.asStateFlow()

    init {
        hydrate()
    }

    fun onAction(action: OnboardingAction) {
        when (action) {
            is OnboardingAction.SelectCurrency -> selectCurrency(action.code)
            is OnboardingAction.SelectLanguage -> selectLanguage(action.code)
            is OnboardingAction.UpdateWalletName -> updateWalletName(action.name)
            is OnboardingAction.SelectWalletIcon -> {
                savedStateHandle[KEY_WALLET_ICON] = action.iconKey
                _uiState.update { it.copy(walletIconKey = action.iconKey) }
            }
            is OnboardingAction.ToggleReminder -> {
                savedStateHandle[KEY_REMINDER_ENABLED] = action.enabled
                _uiState.update {
                    it.copy(reminderEnabled = action.enabled, notificationDenied = false)
                }
            }
            is OnboardingAction.UpdateReminderTime -> {
                savedStateHandle[KEY_REMINDER_HOUR] = action.hour
                savedStateHandle[KEY_REMINDER_MINUTE] = action.minute
                _uiState.update {
                    it.copy(reminderHour = action.hour, reminderMinute = action.minute)
                }
            }
            OnboardingAction.ReportNotificationDenied -> {
                savedStateHandle[KEY_REMINDER_ENABLED] = false
                _uiState.update {
                    it.copy(reminderEnabled = false, notificationDenied = true)
                }
            }
            is OnboardingAction.NavigateToStep -> {
                savedStateHandle[KEY_STEP] = action.step.name
                _uiState.update { it.copy(currentStep = action.step) }
            }
            OnboardingAction.Complete -> complete()
            OnboardingAction.Skip -> skip()
        }
    }

    private fun restoreDraftState(): OnboardingUiState {
        val defaults = OnboardingUiState()
        val restoredStep = savedStateHandle.get<String>(KEY_STEP)
            ?.let { name -> OnboardingStep.entries.firstOrNull { it.name == name } }
            ?: defaults.currentStep
        return defaults.copy(
            currentStep = restoredStep,
            currencyCode = savedStateHandle.get<String>(KEY_CURRENCY) ?: defaults.currencyCode,
            languageCode = savedStateHandle.get<String>(KEY_LANGUAGE) ?: defaults.languageCode,
            walletName = savedStateHandle.get<String>(KEY_WALLET_NAME) ?: defaults.walletName,
            walletIconKey = savedStateHandle.get<String>(KEY_WALLET_ICON) ?: defaults.walletIconKey,
            reminderEnabled = savedStateHandle.get<Boolean>(KEY_REMINDER_ENABLED) ?: defaults.reminderEnabled,
            reminderHour = savedStateHandle.get<Int>(KEY_REMINDER_HOUR) ?: defaults.reminderHour,
            reminderMinute = savedStateHandle.get<Int>(KEY_REMINDER_MINUTE) ?: defaults.reminderMinute,
        )
    }

    private fun clearDraft() {
        savedStateHandle.remove<String>(KEY_STEP)
        savedStateHandle.remove<String>(KEY_CURRENCY)
        savedStateHandle.remove<String>(KEY_LANGUAGE)
        savedStateHandle.remove<String>(KEY_WALLET_NAME)
        savedStateHandle.remove<String>(KEY_WALLET_ICON)
        savedStateHandle.remove<Boolean>(KEY_REMINDER_ENABLED)
        savedStateHandle.remove<Int>(KEY_REMINDER_HOUR)
        savedStateHandle.remove<Int>(KEY_REMINDER_MINUTE)
    }

    private fun hydrate() {
        viewModelScope.launch {
            try {
                val savedCurrency = appSettingsDataStore.currencyCode.first()
                val savedLanguage = appSettingsDataStore.appLanguage.first()
                val savedReminderEnabled = appSettingsDataStore.dailyReminderEnabled.first()
                val savedHour = appSettingsDataStore.reminderHour.first()
                val savedMinute = appSettingsDataStore.reminderMinute.first()
                val wallet = walletRepository.observeActive().first()

                _uiState.update { state ->
                    state.copy(
                        currencyCode = if (savedStateHandle.contains(KEY_CURRENCY)) {
                            state.currencyCode
                        } else {
                            savedCurrency
                        },
                        languageCode = if (savedStateHandle.contains(KEY_LANGUAGE)) {
                            state.languageCode
                        } else {
                            LocaleHelper.normalizeLanguageCode(savedLanguage)
                        },
                        reminderEnabled = if (savedStateHandle.contains(KEY_REMINDER_ENABLED)) {
                            state.reminderEnabled
                        } else {
                            savedReminderEnabled
                        },
                        reminderHour = if (savedStateHandle.contains(KEY_REMINDER_HOUR)) {
                            state.reminderHour
                        } else {
                            savedHour
                        },
                        reminderMinute = if (savedStateHandle.contains(KEY_REMINDER_MINUTE)) {
                            state.reminderMinute
                        } else {
                            savedMinute
                        },
                        walletName = if (savedStateHandle.contains(KEY_WALLET_NAME)) {
                            state.walletName
                        } else {
                            wallet?.name ?: Wallet.default().name
                        },
                        walletIconKey = if (savedStateHandle.contains(KEY_WALLET_ICON)) {
                            state.walletIconKey
                        } else {
                            wallet?.iconKey ?: Wallet.ICON_CASH
                        },
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (!savedStateHandle.contains(KEY_WALLET_NAME)) {
                    _uiState.update { it.copy(walletName = Wallet.default().name) }
                }
            }
        }
    }

    private fun selectCurrency(code: String) {
        savedStateHandle[KEY_CURRENCY] = code
        _uiState.update { it.copy(currencyCode = code) }
    }

    /** Áp ngôn ngữ ngay: ghi DataStore rồi đổi locale để bước sau hiển thị đúng. */
    private fun selectLanguage(code: String) {
        savedStateHandle[KEY_LANGUAGE] = code
        _uiState.update { it.copy(languageCode = code) }
        viewModelScope.launch {
            try {
                val normalized = LocaleHelper.normalizeLanguageCode(code)
                ledgerOrigin.localSettings { appSettingsDataStore.setAppLanguage(normalized) }
                LocaleHelper.applyLocaleAsync(context, normalized)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Không chặn onboarding nếu đổi ngôn ngữ thất bại.
            }
        }
    }

    private fun updateWalletName(name: String) {
        val trimmed = name.take(Wallet.MAX_NAME_LENGTH)
        savedStateHandle[KEY_WALLET_NAME] = trimmed
        _uiState.update { it.copy(walletName = trimmed) }
    }

    private fun skip() {
        if (_uiState.value.isSaving) return
        _uiState.update { it.copy(isSaving = true, saveError = false) }
        viewModelScope.launch {
            try {
                ledgerOrigin.localSettings { appSettingsDataStore.setHasSeenWelcome(true) }
                clearDraft()
                _uiState.update { it.copy(isSaving = false, isCompleted = true) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _uiState.update { it.copy(isSaving = false, saveError = true) }
            }
        }
    }

    private fun complete() {
        val snapshot = _uiState.value
        if (snapshot.isSaving || snapshot.walletName.isBlank()) return

        _uiState.update { it.copy(isSaving = true, saveError = false) }

        viewModelScope.launch {
            try {
                val seeded = withTimeoutOrNull(1_000) {
                    walletRepository.observeAll().first { wallets -> wallets.any { !it.isShared && !it.isArchived } }
                        .firstOrNull { !it.isShared && !it.isArchived && it.isActive }
                }

                val existing = seeded ?: walletRepository.observeAll().first().firstOrNull { !it.isShared && !it.isArchived }
                val target = (existing ?: Wallet.default()).copy(
                    name = snapshot.walletName.trim(),
                    iconKey = snapshot.walletIconKey,
                    isActive = true,
                )
                ledgerOrigin.run { walletRepository.upsertAndSetActive(target) }

                ledgerOrigin.localSettings { appSettingsDataStore.setCurrencyCode(snapshot.currencyCode) }
                val ratesSnapshot = withContext(Dispatchers.IO) {
                    currencyRateRepository.readCachedSnapshot()
                        ?: currencyRateRepository.offlineFallbackSnapshot()
                }
                MoneyFormatter.updateConfig(
                    currencyCode = snapshot.currencyCode,
                    ratePerVnd = CurrencyConverter.ratePerVnd(snapshot.currencyCode, ratesSnapshot.rates),
                )

                ledgerOrigin.localSettings {
                    appSettingsDataStore.setDailyReminderEnabled(snapshot.reminderEnabled)
                    appSettingsDataStore.setReminderTime(snapshot.reminderHour, snapshot.reminderMinute)
                    if (snapshot.reminderEnabled) {
                        ReminderScheduler.scheduleDailyReminder(
                            context,
                            targetHour = snapshot.reminderHour,
                            targetMinute = snapshot.reminderMinute,
                        )
                    } else {
                        ReminderScheduler.cancelDailyReminder(context)
                    }

                    appSettingsDataStore.setHasSeenWelcome(true)
                }
                clearDraft()
                _uiState.update { it.copy(isSaving = false, isCompleted = true) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _uiState.update { it.copy(isSaving = false, saveError = true) }
            }
        }
    }

    private companion object {
        const val KEY_STEP = "onboarding_step"
        const val KEY_CURRENCY = "onboarding_currency"
        const val KEY_LANGUAGE = "onboarding_language"
        const val KEY_WALLET_NAME = "onboarding_wallet_name"
        const val KEY_WALLET_ICON = "onboarding_wallet_icon"
        const val KEY_REMINDER_ENABLED = "onboarding_reminder_enabled"
        const val KEY_REMINDER_HOUR = "onboarding_reminder_hour"
        const val KEY_REMINDER_MINUTE = "onboarding_reminder_minute"
    }
}
