package com.notepay.core.navigation

import androidx.lifecycle.Lifecycle
import androidx.navigation.NavController

/**
 * Pops the back stack only when the current destination is still [Lifecycle.State.RESUMED]
 * and a previous destination exists, preventing double-tap pop crashes or empty back stacks.
 */
fun NavController.safePopBackStack(): Boolean {
    val isResumed = currentBackStackEntry?.lifecycle?.currentState
        ?.isAtLeast(Lifecycle.State.RESUMED) == true
    if (!isResumed || previousBackStackEntry == null) return false
    return popBackStack()
}

/**
 * Navigates with `launchSingleTop = true` only when the current destination is still
 * [Lifecycle.State.RESUMED], preventing duplicate destinations from rapid double-taps.
 */
fun NavController.navigateSingleTop(route: String) {
    val isResumed = currentBackStackEntry?.lifecycle?.currentState
        ?.isAtLeast(Lifecycle.State.RESUMED) == true
    if (!isResumed) return
    navigate(route) {
        launchSingleTop = true
    }
}
