package com.notepay.core.navigation

import android.content.Intent
import com.google.common.truth.Truth.assertThat
import com.notepay.MainDispatcherRule
import com.notepay.core.platform.widget.WidgetConstants
import com.notepay.data.datastore.AppSettingsDataStore
import com.notepay.data.remote.CurrencyRateRepository
import com.notepay.data.remote.CurrencyRateSnapshot
import com.notepay.domain.model.AuthUser
import com.notepay.domain.repository.AuthRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class MainViewModelIntentTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private lateinit var viewModel: MainViewModel

    @Before
    fun setUp() {
        val snapshot = CurrencyRateSnapshot(
            baseCode = "VND",
            rates = emptyMap(),
            lastUpdatedUtc = "",
            nextUpdateEpochSeconds = 0L,
            isOfflineFallback = true,
        )
        val appSettingsDataStore = mockk<AppSettingsDataStore>(relaxed = true) {
            every { themeMode } returns flowOf("system")
            every { themeColor } returns flowOf("default")
            every { appLanguage } returns flowOf("vi")
            every { hasSeenWelcome } returns flowOf(true)
            every { liquidGlassEnabled } returns flowOf(false)
            every { hapticFeedbackEnabled } returns flowOf(true)
            every { homeBackgroundPreset } returns flowOf("default")
            every { homeBackgroundImagePath } returns flowOf(null)
            every { homeBackgroundBlurEnabled } returns flowOf(false)
            every { currencyCode } returns flowOf("VND")
            every { currencySymbolPosition } returns flowOf("after")
            every { currencyThousandSeparator } returns flowOf("dot")
        }
        val authRepository = mockk<AuthRepository>(relaxed = true) {
            every { observeAuthState() } returns flowOf(null)
        }
        val currencyRateRepository = mockk<CurrencyRateRepository>(relaxed = true) {
            every { offlineFallbackSnapshot() } returns snapshot
            every { readCachedSnapshot() } returns null
            coEvery { getVndRatesOrFallback(any()) } returns snapshot
        }

        viewModel = MainViewModel(
            appSettingsDataStore = appSettingsDataStore,
            authRepository = authRepository,
            currencyRateRepository = currencyRateRepository,
        )
    }

    @Test
    fun handleIncomingIntent_allowsAllAllowlistedRoutes() {
        val allowedRoutes = listOf(
            Route.AddTransaction.path,
            Route.Subscription.path,
            Route.Stats.path,
            Route.Home.path,
            Route.BillSplit.path,
        )

        allowedRoutes.forEach { route ->
            val intent = Intent().apply {
                putExtra(WidgetConstants.EXTRA_NAVIGATE_TO, route)
            }
            viewModel.handleIncomingIntent(intent)
            assertThat(viewModel.pendingRoute.value).isEqualTo(route)
            viewModel.onRouteHandled()
            assertThat(viewModel.pendingRoute.value).isNull()
        }
    }

    @Test
    fun handleIncomingIntent_quickAddAction_navigatesToAddTransaction() {
        val intent = Intent(WidgetConstants.ACTION_QUICK_ADD)

        viewModel.handleIncomingIntent(intent)

        assertThat(viewModel.pendingRoute.value).isEqualTo(Route.AddTransaction.path)
    }

    @Test
    fun handleIncomingIntent_rejectsDisallowedAndMaliciousRoutes() {
        val disallowedRoutes = listOf(
            "wallet/123",
            "settings",
            "welcome",
            "",
            "../stats",
            "edit-transaction/42",
            "backup-restore",
            "ai-settings",
            "add-transaction?launchScan=true",
        )

        disallowedRoutes.forEach { maliciousRoute ->
            val intent = Intent().apply {
                putExtra(WidgetConstants.EXTRA_NAVIGATE_TO, maliciousRoute)
            }
            viewModel.handleIncomingIntent(intent)
            assertThat(viewModel.pendingRoute.value).isNull()
        }
    }

    @Test
    fun handleIncomingIntent_nullOrEmptyIntent_leavesPendingRouteNull() {
        viewModel.handleIncomingIntent(null)
        assertThat(viewModel.pendingRoute.value).isNull()

        viewModel.handleIncomingIntent(Intent())
        assertThat(viewModel.pendingRoute.value).isNull()
    }

    @Test
    fun startDestination_emitsOnce_andDoesNotChangeOnLaterWelcomeOrAuthUpdates() {
        val hasSeenWelcomeFlow = MutableStateFlow(false)
        val authFlow = MutableStateFlow<AuthUser?>(null)
        val snapshot = CurrencyRateSnapshot(
            baseCode = "VND",
            rates = emptyMap(),
            lastUpdatedUtc = "",
            nextUpdateEpochSeconds = 0L,
            isOfflineFallback = true,
        )
        val settings = mockk<AppSettingsDataStore>(relaxed = true) {
            every { themeMode } returns flowOf("system")
            every { themeColor } returns flowOf("default")
            every { appLanguage } returns flowOf("vi")
            every { hasSeenWelcome } returns hasSeenWelcomeFlow
            every { liquidGlassEnabled } returns flowOf(false)
            every { hapticFeedbackEnabled } returns flowOf(true)
            every { homeBackgroundPreset } returns flowOf("default")
            every { homeBackgroundImagePath } returns flowOf(null)
            every { homeBackgroundBlurEnabled } returns flowOf(false)
            every { currencyCode } returns flowOf("VND")
            every { currencySymbolPosition } returns flowOf("after")
            every { currencyThousandSeparator } returns flowOf("dot")
        }
        val authRepo = mockk<AuthRepository>(relaxed = true) {
            every { observeAuthState() } returns authFlow
        }
        val ratesRepo = mockk<CurrencyRateRepository>(relaxed = true) {
            every { offlineFallbackSnapshot() } returns snapshot
            every { readCachedSnapshot() } returns null
            coEvery { getVndRatesOrFallback(any()) } returns snapshot
        }

        val onboardingVm = MainViewModel(
            appSettingsDataStore = settings,
            authRepository = authRepo,
            currencyRateRepository = ratesRepo,
        )

        assertThat(onboardingVm.startDestination.value).isEqualTo(Route.Welcome.path)

        hasSeenWelcomeFlow.value = true
        authFlow.value = AuthUser(uid = "user-1")

        assertThat(onboardingVm.startDestination.value).isEqualTo(Route.Welcome.path)
    }
}
