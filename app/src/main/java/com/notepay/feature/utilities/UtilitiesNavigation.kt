package com.notepay.feature.utilities

import androidx.compose.runtime.LaunchedEffect
import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.core.navigation.PredictiveBackDestination
import com.notepay.core.navigation.Route
import com.notepay.core.navigation.navigateSingleTop
import com.notepay.core.navigation.safePopBackStack
import com.notepay.feature.backup.BackupRestoreScreen
import com.notepay.feature.category.CategoryManagementScreen
import com.notepay.feature.settings.AboutScreen
import com.notepay.feature.settings.ai.AiSettingsScreen
import com.notepay.feature.settings.appearance.AppearanceLanguageScreen
import com.notepay.feature.settings.currency.CurrencyConverterScreen
import com.notepay.feature.settings.currency.CurrencySettingsScreen
import com.notepay.feature.settings.notification.NotificationSettingsScreen

fun NavGraphBuilder.utilitiesGraph(
    navController: NavController,
    onFeedback: suspend (UiFeedback) -> Boolean,
    onNavigateToTab: ((Route) -> Unit)? = null,
) {
    composable(Route.Utilities.path) {
        if (onNavigateToTab != null) {
            LaunchedEffect(Unit) {
                // Graph này chính là tab Utilities; host tự quy đổi route -> trang pager.
                onNavigateToTab(Route.Utilities)
                navController.popBackStack(Route.Home.path, inclusive = false)
            }
        } else {
            UtilitiesScreen(
                onFeedback = onFeedback,
                onNavigateToBillSplit = { navController.navigateSingleTop(Route.BillSplit.path) },
                onNavigateToSubscription = { navController.navigateSingleTop(Route.Subscription.path) },
                onNavigateToCurrencySettings = { navController.navigateSingleTop(Route.CurrencySettings.path) },
                onNavigateToCategoryManagement = { navController.navigateSingleTop(Route.CategoryManagement.path) },
                onNavigateToAppearanceLanguage = { navController.navigateSingleTop(Route.AppearanceLanguage.path) },
                onNavigateToAiSettings = { navController.navigateSingleTop(Route.AiSettings.path) },
                onNavigateToBackupRestore = { navController.navigateSingleTop(Route.BackupRestore.path) },
                onNavigateToNotificationSettings = { navController.navigateSingleTop(Route.NotificationSettings.path) },
                onNavigateToAbout = { navController.navigateSingleTop(Route.About.path) },
                onNavigateToDebtManagement = { navController.navigateSingleTop(Route.DebtManagement.path) },
            )
        }
    }
    utilitiesSettingsDestinations(navController = navController, onFeedback = onFeedback)
}

private fun NavGraphBuilder.utilitiesSettingsDestinations(
    navController: NavController,
    onFeedback: suspend (UiFeedback) -> Boolean,
) {
    composable(Route.CurrencySettings.path) {
        PredictiveBackDestination(onBack = { navController.safePopBackStack() }) {
            CurrencySettingsScreen(
                onBack = { navController.safePopBackStack() },
                onOpenConverter = { navController.navigateSingleTop(Route.CurrencyConverter.path) },
                onFeedback = onFeedback,
            )
        }
    }
    composable(Route.CurrencyConverter.path) {
        PredictiveBackDestination(onBack = { navController.safePopBackStack() }) {
            CurrencyConverterScreen(onBack = { navController.safePopBackStack() })
        }
    }
    composable(Route.CategoryManagement.path) {
        PredictiveBackDestination(onBack = { navController.safePopBackStack() }) {
            CategoryManagementScreen(
                onBack = { navController.safePopBackStack() },
                onFeedback = onFeedback,
            )
        }
    }
    composable(Route.AppearanceLanguage.path) {
        PredictiveBackDestination(onBack = { navController.safePopBackStack() }) {
            AppearanceLanguageScreen(onBack = { navController.safePopBackStack() })
        }
    }
    composable(Route.AiSettings.path) {
        PredictiveBackDestination(onBack = { navController.safePopBackStack() }) {
            AiSettingsScreen(
                onBack = { navController.safePopBackStack() },
                onFeedback = onFeedback,
            )
        }
    }
    composable(Route.BackupRestore.path) {
        PredictiveBackDestination(onBack = { navController.safePopBackStack() }) {
            BackupRestoreScreen(onBack = { navController.safePopBackStack() })
        }
    }
    composable(Route.NotificationSettings.path) {
        PredictiveBackDestination(onBack = { navController.safePopBackStack() }) {
            NotificationSettingsScreen(
                onBack = { navController.safePopBackStack() },
                onFeedback = onFeedback,
            )
        }
    }
    composable(Route.About.path) {
        PredictiveBackDestination(onBack = { navController.safePopBackStack() }) {
            AboutScreen(
                onBack = { navController.safePopBackStack() },
                onReplayOnboarding = { navController.navigateSingleTop(Route.Welcome.path) },
            )
        }
    }
}
