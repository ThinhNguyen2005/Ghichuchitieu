package com.notepay

import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.notepay.core.designsystem.adaptive.ProvideWindowLayout
import com.notepay.core.designsystem.component.button.SeasonalAccent
import com.notepay.core.designsystem.component.effect.LocalAppAtmosphericBackground
import com.notepay.core.designsystem.component.effect.ProvideAmbientMotionState
import com.notepay.core.designsystem.theme.NotePayTheme
import com.notepay.core.designsystem.theme.SeasonalEvent
import com.notepay.core.designsystem.theme.resolveAccent
import com.notepay.core.navigation.DatabaseRecoveryScreen
import com.notepay.core.navigation.MainViewModel
import com.notepay.core.navigation.RestoreRecoveryScreen
import com.notepay.data.backup.RestoreCoordinator
import com.notepay.data.backup.RestoreUiStatus
import com.notepay.core.navigation.NotePayNavHost
import com.notepay.core.navigation.Route
import com.notepay.core.navigation.rememberNotePayReducedMotion
import com.notepay.core.platform.observeSeasonalDates
import com.notepay.core.platform.widget.WidgetConstants
import com.notepay.core.platform.widget.WidgetUpdateHelper
import com.notepay.data.local.DatabaseReadiness
import com.notepay.data.local.LedgerAuthority
import com.notepay.domain.repository.AuthRepository
import com.notepay.data.local.QuarantineStatus
import com.notepay.core.navigation.QuarantineNotice
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject lateinit var databaseReadiness: DatabaseReadiness
    @Inject lateinit var restoreCoordinator: RestoreCoordinator
    @Inject lateinit var ledgerAuthority: LedgerAuthority
    @Inject lateinit var authRepository: AuthRepository
    @Inject lateinit var quarantineStatus: QuarantineStatus

    private enum class Startup { CHECKING, READY, BLOCKED }
    private var startup by mutableStateOf(Startup.CHECKING)
    private var pendingLaunchIntent = false
    private var databaseCheck: Job? = null
    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        val splashScreen = installSplashScreen()

        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            setRecentsScreenshotEnabled(false)
        }
        pendingLaunchIntent = savedInstanceState?.getBoolean(PENDING_LAUNCH_INTENT)
            ?: true
        checkDatabase()
        splashScreen.setKeepOnScreenCondition {
            startup == Startup.READY && restoreCoordinator.state.value == RestoreUiStatus.Ready &&
                (viewModel.startDestination.value == null || viewModel.initialAppearance.value == null)
        }

        setContent {
            if (startup != Startup.READY) {
                NotePayTheme {
                    DatabaseRecoveryScreen(
                        checking = startup == Startup.CHECKING,
                        onRetry = { checkDatabase(retry = true) },
                    )
                }
                return@setContent
            }
            // Keep auth selection/token observation alive even while the financial NavHost is absent.
            val authUser by viewModel.authUser.collectAsStateWithLifecycle()
            val permit by ledgerAuthority.permit.collectAsStateWithLifecycle()
            val quarantine by quarantineStatus.summary.collectAsStateWithLifecycle(initialValue = null)
            val restoreStatus by restoreCoordinator.state.collectAsStateWithLifecycle()
            if (restoreStatus != RestoreUiStatus.Ready) {
                NotePayTheme {
                    RestoreRecoveryScreen(
                        state = restoreStatus,
                        onRetryPending = restoreCoordinator::retryPending,
                        onRetryStatus = restoreCoordinator::retryStatus,
                        onDismiss = restoreCoordinator::dismissNotice,
                        requestCredential = restoreCoordinator::requestLegacyCredential,
                        finishCredential = restoreCoordinator::finishLegacyCredential,
                    )
                }
                return@setContent
            }
            var admissionWaiting by remember { mutableStateOf(true) }
            var admissionRetrying by remember { mutableStateOf(false) }
            LaunchedEffect(permit) {
                if (permit == null) {
                    viewModel.onRouteHandled()
                    admissionWaiting = true
                    delay(4_000L)
                    admissionWaiting = false
                } else {
                    admissionWaiting = false
                    handlePendingIntent()
                }
            }
            if (permit == null) {
                NotePayTheme {
                    DatabaseRecoveryScreen(
                        checking = admissionWaiting || admissionRetrying,
                        onRetry = {
                            if (!admissionRetrying) {
                                admissionRetrying = true
                                lifecycleScope.launch {
                                    try {
                                        authRepository.retryLedgerAdmission()
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        // The safe closed state remains; retry is still available.
                                    } finally {
                                        admissionRetrying = false
                                    }
                                }
                            }
                        },
                    )
                }
                return@setContent
            }
            val appearance by viewModel.initialAppearance.collectAsStateWithLifecycle()
            val glassEnabled by viewModel.liquidGlassEnabled.collectAsStateWithLifecycle()
            val hapticEnabled by viewModel.hapticFeedbackEnabled.collectAsStateWithLifecycle()
            val targetRoute by viewModel.pendingRoute.collectAsStateWithLifecycle()
            val startDestination by viewModel.startDestination.collectAsStateWithLifecycle()
            val backgroundConfig by viewModel.appBackgroundConfig.collectAsStateWithLifecycle()

            if (startDestination != null && appearance != null) {
                val settings = appearance ?: return@setContent
                val systemDark = isSystemInDarkTheme()
                val darkTheme = when (settings.themeMode) {
                    "light" -> false
                    "dark" -> true
                    else -> systemDark
                }
                val reduceMotion = rememberNotePayReducedMotion()
                val seasonalEnabled = settings.seasonalThemesEnabled
                val seasonalFlow = remember(seasonalEnabled) {
                    if (seasonalEnabled) {
                        observeSeasonalDates(applicationContext).map { SeasonalEvent.on(it).resolveAccent(true) }
                    } else {
                        flowOf(SeasonalAccent.None)
                    }
                }
                val seasonalAccent by seasonalFlow.collectAsStateWithLifecycle(
                    initialValue = SeasonalAccent.None,
                )

                DisposableEffect(darkTheme) {
                    val barStyle = if (darkTheme) {
                        SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(
                            android.graphics.Color.TRANSPARENT,
                            android.graphics.Color.TRANSPARENT,
                        )
                    }
                    enableEdgeToEdge(statusBarStyle = barStyle, navigationBarStyle = barStyle)
                    onDispose { }
                }

                ProvideWindowLayout {
                    NotePayTheme(
                        themeMode = settings.themeMode,
                        themeColor = settings.themeColor,
                        appLanguage = settings.appLanguage,
                        reduceMotion = reduceMotion,
                        seasonalAccent = if (seasonalEnabled) seasonalAccent else SeasonalAccent.None,
                    ) {
                        CompositionLocalProvider(LocalAppAtmosphericBackground provides backgroundConfig) {
                            ProvideAmbientMotionState {
                                Column(Modifier.fillMaxSize()) {
                                    quarantine?.let { QuarantineNotice(it, viewModel::openBackupRecovery) }
                                    Box(Modifier.weight(1f)) {
                                        key(permit) {
                                            NotePayNavHost(
                                                authUser = authUser,
                                                startDestination = startDestination ?: Route.Home.path,
                                                liquidGlassEnabled = glassEnabled,
                                                hapticFeedbackEnabled = hapticEnabled,
                                                pendingRoute = targetRoute,
                                                onRouteHandled = viewModel::onRouteHandled,
                                                onCompleteWelcome = viewModel::completeWelcome,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                NotePayTheme {
                    DatabaseRecoveryScreen(checking = true, onRetry = {})
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingLaunchIntent = true
        if (startup == Startup.READY && restoreCoordinator.state.value == RestoreUiStatus.Ready &&
            ledgerAuthority.permit.value != null) handlePendingIntent()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(PENDING_LAUNCH_INTENT, pendingLaunchIntent)
        super.onSaveInstanceState(outState)
    }

    private fun checkDatabase(retry: Boolean = false) {
        if (databaseCheck?.isActive == true) return
        startup = Startup.CHECKING
        databaseCheck = lifecycleScope.launch {
            if (databaseReadiness.ensureReady(retry)) {
                restoreCoordinator.refreshAfterDatabaseOpen()
                startup = Startup.READY
                if (restoreCoordinator.state.value == RestoreUiStatus.Ready && ledgerAuthority.permit.value != null) handlePendingIntent()
                // Widgets may have been replaced by an unavailable view while
                // storage was blocked. Refresh them immediately after recovery.
                if (restoreCoordinator.state.value == RestoreUiStatus.Ready) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        runCatching { WidgetUpdateHelper.notifyWidgetsDataChanged(applicationContext) }
                    }
                }
            } else {
                startup = Startup.BLOCKED
            }
        }
    }

    private fun handlePendingIntent() {
        if (!pendingLaunchIntent) return
        viewModel.handleIncomingIntent(intent)
        intent?.removeExtra(WidgetConstants.EXTRA_NAVIGATE_TO)
        pendingLaunchIntent = false
    }

    private companion object {
        const val PENDING_LAUNCH_INTENT = "storage_pending_launch_intent"
    }
}
