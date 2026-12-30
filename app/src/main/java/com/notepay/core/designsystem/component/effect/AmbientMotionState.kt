package com.notepay.core.designsystem.component.effect

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.notepay.core.navigation.rememberNotePayReducedMotion

/**
 * Returns `true` only when ambient animations should tick: system reduced-motion is disabled
 * AND the host [Lifecycle] is at least [Lifecycle.State.STARTED].
 *
 * Components hosting infinite transitions should branch on this flag so tickers are disposed
 * cleanly when the app moves to the background.
 */
@Composable
fun rememberAmbientAnimationActive(): Boolean {
    val reducedMotion = rememberNotePayReducedMotion()
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    return !reducedMotion && lifecycleState.isAtLeast(Lifecycle.State.STARTED)
}
