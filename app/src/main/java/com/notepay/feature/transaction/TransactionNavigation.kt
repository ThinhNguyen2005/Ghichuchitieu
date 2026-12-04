package com.notepay.feature.transaction

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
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
import com.notepay.feature.transaction.detail.TransactionDetailScreen
import com.notepay.feature.transaction.form.TransactionFormSaveResult
import com.notepay.feature.transaction.form.TransactionFormScreen
import com.notepay.feature.transaction.form.TransactionFormViewModel
import com.notepay.feature.transaction.list.TransactionListRoute

fun NavGraphBuilder.transactionGraph(
    navController: NavController,
    showFeedback: suspend (UiFeedback) -> Boolean,
    onTransactionSaved: (NavBackStackEntry, TransactionFormSaveResult) -> Unit,
) {
    transactionFormDestinations(navController, onTransactionSaved)
    transactionBrowseDestinations(navController, showFeedback)
}

private fun NavGraphBuilder.transactionFormDestinations(
    navController: NavController,
    onTransactionSaved: (NavBackStackEntry, TransactionFormSaveResult) -> Unit,
) {
    composable(
        route = Route.AddTransaction.ROUTE,
        arguments = listOf(
            navArgument(Route.AddTransaction.ARG_LAUNCH_SCAN) {
                type = NavType.BoolType
                defaultValue = false
            },
        ),
    ) { entry ->
        val launchScanArg = entry.arguments?.getBoolean(Route.AddTransaction.ARG_LAUNCH_SCAN) ?: false
        LaunchedEffect(entry, launchScanArg) {
            val isHandled = entry.savedStateHandle.get<Boolean>("launchScanHandled") == true
            if (launchScanArg && !isHandled) {
                entry.savedStateHandle["launchScan"] = true
                entry.savedStateHandle["launchScanHandled"] = true
            } else if (!launchScanArg) {
                entry.savedStateHandle["launchScanHandled"] = false
            }
        }
        val launchScan by entry.savedStateHandle
            .getStateFlow("launchScan", false)
            .collectAsStateWithLifecycle()

        val viewModel: TransactionFormViewModel = hiltViewModel()
        PredictiveBackDestination(
            onBack = { navController.safePopBackStack() },
            canGoBack = { !viewModel.state.value.isSaving },
        ) {
            TransactionFormScreen(
                onSaved = { onTransactionSaved(entry, it) },
                onBack = { navController.safePopBackStack() },
                onOpenAiSettings = { navController.navigateSingleTop(Route.AiSettings.path) },
                initialLaunchScan = launchScan,
                onClearLaunchScan = { entry.savedStateHandle["launchScan"] = false },
                viewModel = viewModel,
            )
        }
    }
    composable(
        route = Route.EditTransaction.ROUTE,
        arguments = listOf(navArgument(Route.EditTransaction.ARG_ID) { type = NavType.LongType }),
    ) { entry ->
        val viewModel: TransactionFormViewModel = hiltViewModel()
        PredictiveBackDestination(
            onBack = { navController.safePopBackStack() },
            canGoBack = { !viewModel.state.value.isSaving },
        ) {
            TransactionFormScreen(
                onSaved = { onTransactionSaved(entry, it) },
                onBack = { navController.safePopBackStack() },
                onOpenAiSettings = { navController.navigateSingleTop(Route.AiSettings.path) },
                viewModel = viewModel,
            )
        }
    }
}

private fun NavGraphBuilder.transactionBrowseDestinations(
    navController: NavController,
    showFeedback: suspend (UiFeedback) -> Boolean,
) {
    composable(
        route = Route.TransactionDetail.ROUTE,
        arguments = listOf(navArgument(Route.TransactionDetail.ARG_ID) { type = NavType.LongType }),
    ) {
        PredictiveBackDestination(onBack = { navController.safePopBackStack() }) {
            TransactionDetailScreen(
                onBack = { navController.safePopBackStack() },
                onEdit = { id -> navController.navigateSingleTop(Route.EditTransaction(id).path) },
                onCreateBillSplit = { txId ->
                    navController.navigateSingleTop(Route.BillSplit.withCreate(txId))
                },
                onCreateSubscription = { name, amountCents ->
                    navController.navigateSingleTop(Route.Subscription.withCreate(name, amountCents))
                },
                onFeedback = showFeedback,
            )
        }
    }
    composable(
        route = "${Route.TransactionList.path}?walletId={walletId}",
        arguments = listOf(
            navArgument("walletId") {
                type = NavType.StringType
                nullable = true
                defaultValue = null
            },
        ),
    ) {
        PredictiveBackDestination(onBack = { navController.safePopBackStack() }) {
            TransactionListRoute(
                onBack = { navController.safePopBackStack() },
                onTransactionClick = { txId ->
                    navController.navigateSingleTop(Route.TransactionDetail(txId).path)
                },
                onEditTransaction = { txId ->
                    navController.navigateSingleTop(Route.EditTransaction(txId).path)
                },
                // Pane chi tiết ở chế độ Expanded dùng chung hai đích này với route chi tiết.
                onCreateBillSplit = { txId ->
                    navController.navigateSingleTop(Route.BillSplit.withCreate(txId))
                },
                onCreateSubscription = { name, amountCents ->
                    navController.navigateSingleTop(Route.Subscription.withCreate(name, amountCents))
                },
                onFeedback = showFeedback,
            )
        }
    }
}
