package com.notepay.feature.assets.main

import androidx.compose.runtime.LaunchedEffect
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
import com.notepay.feature.assets.main.sheet.AddWalletScreen
import com.notepay.feature.assets.shared.SharedWalletMembersScreen

fun NavGraphBuilder.walletGraph(
    navController: NavController,
    showFeedback: suspend (UiFeedback) -> Boolean,
    onWalletSaved: (NavBackStackEntry, UiFeedback) -> Unit,
    onNavigateToTab: ((Route) -> Unit)? = null,
) {
    composable(Route.Assets.path) {
        if (onNavigateToTab != null) {
            LaunchedEffect(Unit) {
                // Graph này chính là tab Assets; host tự quy đổi route -> trang pager.
                onNavigateToTab(Route.Assets)
                navController.popBackStack(Route.Home.path, inclusive = false)
            }
        } else {
            AssetsScreen(
                onAddWallet = { navController.navigateSingleTop(Route.AddWallet.path) },
                onEditWallet = { walletId ->
                    navController.navigateSingleTop(Route.EditWallet(walletId).path)
                },
                onWalletClick = { walletId ->
                    navController.navigateSingleTop("${Route.TransactionList.path}?walletId=$walletId")
                },
                onOpenSharedMembers = { walletId ->
                    navController.navigateSingleTop(Route.SharedWalletMembers(walletId).path)
                },
                onFeedback = showFeedback,
                onNavigateToDebtManagement = {
                    navController.navigateSingleTop(Route.DebtManagement.path)
                },
            )
        }
    }
    composable(Route.AddWallet.path) { entry ->
        PredictiveBackDestination(onBack = { navController.safePopBackStack() }) {
            AddWalletScreen(
                onSaved = { onWalletSaved(entry, it) },
                onBack = { navController.safePopBackStack() },
                onFeedback = showFeedback,
            )
        }
    }
    composable(
        route = Route.EditWallet.ROUTE,
        arguments = listOf(
            navArgument(Route.EditWallet.ARG_ID) { type = NavType.LongType },
        ),
    ) { entry ->
        PredictiveBackDestination(onBack = { navController.safePopBackStack() }) {
            AddWalletScreen(
                onSaved = { onWalletSaved(entry, it) },
                onBack = { navController.safePopBackStack() },
                onFeedback = showFeedback,
            )
        }
    }
    composable(
        route = Route.SharedWalletMembers.ROUTE,
        arguments = listOf(
            navArgument(Route.SharedWalletMembers.ARG_WALLET_ID) { type = NavType.LongType },
        ),
    ) {
        PredictiveBackDestination(onBack = { navController.safePopBackStack() }) {
            SharedWalletMembersScreen(
                onBack = { navController.safePopBackStack() },
                onFeedback = showFeedback,
            )
        }
    }
}
