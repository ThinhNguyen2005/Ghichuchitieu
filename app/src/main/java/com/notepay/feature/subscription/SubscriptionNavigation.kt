package com.notepay.feature.subscription

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.core.navigation.PredictiveBackDestination
import com.notepay.core.navigation.Route
import com.notepay.core.navigation.safePopBackStack
import com.notepay.feature.subscription.main.SubscriptionScreen

fun NavGraphBuilder.subscriptionScreen(
    navController: NavController,
    navigationBarOffset: Float = 0f,
    showFeedback: suspend (UiFeedback) -> Boolean = { false },
) {
    composable(
        route = Route.Subscription.ROUTE,
        arguments = listOf(
            navArgument(Route.Subscription.ARG_SHOW_CREATE) {
                type = NavType.BoolType
                defaultValue = false
            },
            navArgument(Route.Subscription.ARG_PREFILL_NAME) {
                type = NavType.StringType
                nullable = true
                defaultValue = null
            },
            navArgument(Route.Subscription.ARG_PREFILL_AMOUNT_CENTS) {
                type = NavType.LongType
                defaultValue = -1L
            },
        ),
    ) { backStackEntry ->
        val showCreateArg = backStackEntry.arguments
            ?.getBoolean(Route.Subscription.ARG_SHOW_CREATE) ?: false
        val prefillNameArg = backStackEntry.arguments
            ?.getString(Route.Subscription.ARG_PREFILL_NAME)
            ?.takeIf { it.isNotBlank() }
        val prefillAmountArg = backStackEntry.arguments
            ?.getLong(Route.Subscription.ARG_PREFILL_AMOUNT_CENTS)
            ?.takeIf { it > 0L }

        LaunchedEffect(backStackEntry, showCreateArg, prefillNameArg, prefillAmountArg) {
            val isHandled = backStackEntry.savedStateHandle.get<Boolean>("showCreateHandled") == true
            if (showCreateArg && !isHandled) {
                backStackEntry.savedStateHandle["prefillName"] = prefillNameArg
                backStackEntry.savedStateHandle["prefillAmountCents"] = prefillAmountArg
                backStackEntry.savedStateHandle["showCreate"] = true
                backStackEntry.savedStateHandle["showCreateHandled"] = true
            } else if (!showCreateArg) {
                backStackEntry.savedStateHandle["showCreateHandled"] = false
            }
        }

        val showCreate by backStackEntry.savedStateHandle
            .getStateFlow("showCreate", false)
            .collectAsStateWithLifecycle()
        val prefillName by backStackEntry.savedStateHandle
            .getStateFlow<String?>("prefillName", null)
            .collectAsStateWithLifecycle()
        val prefillAmountCents by backStackEntry.savedStateHandle
            .getStateFlow<Long?>("prefillAmountCents", null)
            .collectAsStateWithLifecycle()

        PredictiveBackDestination(onBack = { navController.safePopBackStack() }) {
            SubscriptionScreen(
                navigationBarOffset = navigationBarOffset,
                initialShowCreate = showCreate,
                initialPrefillName = prefillName,
                initialPrefillAmountCents = prefillAmountCents,
                onBack = { navController.safePopBackStack() },
                onClearShowCreate = {
                    backStackEntry.savedStateHandle["showCreate"] = false
                    backStackEntry.savedStateHandle["prefillName"] = null
                    backStackEntry.savedStateHandle["prefillAmountCents"] = null
                },
                onFeedback = showFeedback,
            )
        }
    }
}
