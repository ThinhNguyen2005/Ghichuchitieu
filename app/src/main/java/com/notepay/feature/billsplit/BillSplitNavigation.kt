package com.notepay.feature.billsplit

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
import com.notepay.feature.billsplit.main.BillSplitScreen
import com.notepay.feature.billsplit.main.detail.DebtorDetailScreen

fun NavGraphBuilder.billSplitGraph(
    navController: NavController,
    showFeedback: suspend (UiFeedback) -> Boolean,
    onFeedbackAfterReturn: (NavBackStackEntry, UiFeedback) -> Unit = { _, _ -> },
) {
    composable(
        route = Route.BillSplit.ROUTE,
        arguments = listOf(
            navArgument(Route.BillSplit.ARG_SHOW_CREATE) {
                type = NavType.BoolType
                defaultValue = false
            },
            navArgument(Route.BillSplit.ARG_TRANSACTION_ID) {
                type = NavType.LongType
                defaultValue = -1L
            },
        ),
    ) { backStackEntry ->
        val showCreateArg = backStackEntry.arguments
            ?.getBoolean(Route.BillSplit.ARG_SHOW_CREATE) ?: false
        val transactionIdArg = backStackEntry.arguments
            ?.getLong(Route.BillSplit.ARG_TRANSACTION_ID)
            ?.takeIf { it > 0L }

        LaunchedEffect(backStackEntry, showCreateArg, transactionIdArg) {
            val isHandled = backStackEntry.savedStateHandle.get<Boolean>("showCreateHandled") == true
            if (showCreateArg && !isHandled) {
                backStackEntry.savedStateHandle["initialTransactionId"] = transactionIdArg
                backStackEntry.savedStateHandle["showCreate"] = true
                backStackEntry.savedStateHandle["showCreateHandled"] = true
            } else if (!showCreateArg) {
                backStackEntry.savedStateHandle["showCreateHandled"] = false
            }
        }

        val showCreate by backStackEntry.savedStateHandle
            .getStateFlow("showCreate", false)
            .collectAsStateWithLifecycle()
        val initialTransactionId by backStackEntry.savedStateHandle
            .getStateFlow<Long?>("initialTransactionId", null)
            .collectAsStateWithLifecycle()

        PredictiveBackDestination(onBack = { navController.safePopBackStack() }) {
            BillSplitScreen(
                onDebtorClick = { debtorName ->
                    navController.navigateSingleTop(Route.DebtorDetail(debtorName).path)
                },
                onFeedback = showFeedback,
                onBack = { navController.safePopBackStack() },
                onAddExpense = {
                    navController.navigateSingleTop(Route.AddTransaction.path)
                },
                initialShowCreate = showCreate,
                initialTransactionId = initialTransactionId,
                onClearShowCreate = {
                    backStackEntry.savedStateHandle["showCreate"] = false
                    backStackEntry.savedStateHandle["initialTransactionId"] = null
                },
            )
        }
    }
    composable(
        route = Route.DebtorDetail.ROUTE,
        arguments = listOf(navArgument(Route.DebtorDetail.ARG_NAME) { type = NavType.StringType }),
    ) { backStackEntry ->
        val debtorName = backStackEntry.arguments?.getString(Route.DebtorDetail.ARG_NAME).orEmpty()
        PredictiveBackDestination(onBack = { navController.safePopBackStack() }) {
            DebtorDetailScreen(
                debtorName = debtorName,
                onBack = { navController.safePopBackStack() },
                onFeedback = showFeedback,
                onSettled = { feedback -> onFeedbackAfterReturn(backStackEntry, feedback) },
            )
        }
    }
}
