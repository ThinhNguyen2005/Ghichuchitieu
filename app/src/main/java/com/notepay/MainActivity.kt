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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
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
import com.notepay.core.navigation.NotePayNavHost
import com.notepay.core.navigation.Route
import com.notepay.core.navigation.rememberNotePayReducedMotion
import com.notepay.core.platform.observeSeasonalDates
import com.notepay.core.platform.widget.WidgetConstants
import com.notepay.core.platform.widget.WidgetUpdateHelper
import com.notepay.data.local.DatabaseReadiness
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject lateinit var databaseReadiness: DatabaseReadiness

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
            startup == Startup.READY &&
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
            val appearance by viewModel.initialAppearance.collectAsStateWithLifecycle()
            val glassEnabled by viewModel.liquidGlassEnabled.collectAsStateWithLifecycle()
            val hapticEnabled by viewModel.hapticFeedbackEnabled.collectAsStateWithLifecycle()
            val targetRoute by viewModel.pendingRoute.collectAsStateWithLifecycle()
            val startDestination by viewModel.startDestination.collectAsStateWithLifecycle()
            val authUser by viewModel.authUser.collectAsStateWithLifecycle()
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
        if (startup == Startup.READY) handlePendingIntent()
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
                startup = Startup.READY
                handlePendingIntent()
                // Widgets may have been replaced by an unavailable view while
                // storage was blocked. Refresh them immediately after recovery.
                if (retry) {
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
