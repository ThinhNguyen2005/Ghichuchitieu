package com.notepay.feature.debt

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.core.navigation.PredictiveBackDestination
import com.notepay.core.navigation.Route
import com.notepay.core.navigation.navigateSingleTop
import com.notepay.core.navigation.safePopBackStack
import com.notepay.feature.debt.detail.DebtDetailScreen
import com.notepay.feature.debt.management.DebtManagementScreen

fun NavGraphBuilder.debtGraph(
    navController: NavController,
    showFeedback: suspend (UiFeedback) -> Boolean,
    onFeedbackAfterReturn: (NavBackStackEntry, UiFeedback) -> Unit,
    onDismissFeedback: () -> Unit = {},
) {
    composable(
        route = Route.DebtManagement.ROUTE,
        arguments = listOf(
            navArgument(Route.DebtManagement.ARG_SHOW_CREATE) {
                type = NavType.BoolType
                defaultValue = false
            },
        ),
    ) { backStackEntry ->
        val showCreateArg = backStackEntry.arguments?.getBoolean(Route.DebtManagement.ARG_SHOW_CREATE) ?: false
        LaunchedEffect(backStackEntry, showCreateArg) {
            val isHandled = backStackEntry.savedStateHandle.get<Boolean>("showCreateHandled") == true
            if (showCreateArg && !isHandled) {
                backStackEntry.savedStateHandle["showCreate"] = true
                backStackEntry.savedStateHandle["showCreateHandled"] = true
            } else if (!showCreateArg) {
                backStackEntry.savedStateHandle["showCreateHandled"] = false
            }
        }

        val showCreate by backStackEntry.savedStateHandle
            .getStateFlow("showCreate", false)
            .collectAsStateWithLifecycle()

        PredictiveBackDestination(onBack = { navController.safePopBackStack() }) {
            DebtManagementScreen(
                onBack = { navController.safePopBackStack() },
                onDebtClick = { debtId ->
                    onDismissFeedback()
                    navController.navigateSingleTop(Route.DebtDetail(debtId).path)
                },
                onFeedback = showFeedback,
                initialShowCreate = showCreate,
                onClearShowCreate = {
                    backStackEntry.savedStateHandle["showCreate"] = false
                },
            )
        }
    }

    composable(
        route = Route.DebtDetail.ROUTE,
        arguments = listOf(
            navArgument(Route.DebtDetail.ARG_ID) { type = NavType.LongType },
        ),
    ) { entry ->
        PredictiveBackDestination(onBack = { navController.safePopBackStack() }) {
            DebtDetailScreen(
                onBack = { navController.safePopBackStack() },
                onFeedback = showFeedback,
                onDeleted = { feedback -> onFeedbackAfterReturn(entry, feedback) },
            )
        }
    }
}
