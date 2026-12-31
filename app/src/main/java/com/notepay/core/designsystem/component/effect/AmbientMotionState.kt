package com.notepay.core.designsystem.component.effect

import android.content.Context
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner

/**
 * A shared gate is scoped to the lifecycle owner that actually drives it.
 * Keep the raw Boolean private so consumers cannot bypass the owner check.
 */
private data class AmbientMotionGate(
    val owner: LifecycleOwner,
    val allowed: Boolean,
    val readReducedMotion: (() -> Boolean)?,
)

private val LocalAmbientMotionGate = compositionLocalOf<AmbientMotionGate?> { null }

/**
 * Pure gating rule for ambient/infinite animations: enabled only when reduced-motion is off
 * and the host [Lifecycle] is at least [Lifecycle.State.STARTED].
 */
internal fun isAmbientAnimationActive(
    reducedMotion: Boolean,
    lifecycleState: Lifecycle.State,
): Boolean = !reducedMotion && lifecycleState.isAtLeast(Lifecycle.State.STARTED)

private fun readSystemReducedMotion(context: Context): Boolean =
    runCatching {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) == 0f
    }.getOrDefault(false)

/**
 * Provides a shared ambient motion gate driven by a single
 * [LifecycleEventObserver] attached to the current [LocalLifecycleOwner].
 *
 * The reduced-motion flag is read once on attach and refreshed on
 * [Lifecycle.Event.ON_START] and [Lifecycle.Event.ON_RESUME] without Activity recreation.
 * The observer is guaranteed to be removed when this composable leaves the composition.
 *
 * @param readReducedMotion Optional override for reading the system reduced-motion setting
 * (primarily for deterministic tests). Invoked initially on attach and on `ON_START`/`ON_RESUME`.
 */
@Composable
fun ProvideAmbientMotionState(
    readReducedMotion: (() -> Boolean)? = null,
    content: @Composable () -> Unit,
) {
    val owner = LocalLifecycleOwner.current
    val allowed = rememberObservedAmbientAnimationActive(readReducedMotion = readReducedMotion)
    CompositionLocalProvider(
        LocalAmbientMotionGate provides AmbientMotionGate(owner, allowed, readReducedMotion),
        content = content,
    )
}

/**
 * Returns `true` only when ambient animations should tick: system reduced-motion is disabled
 * AND the host [Lifecycle] is at least [Lifecycle.State.STARTED].
 *
 * Components hosting infinite transitions should branch on this flag so tickers are disposed
 * cleanly when the app moves to the background. When a [ProvideAmbientMotionState] ancestor
 * with the same lifecycle owner is installed, this shares its observer and settings read.
 * A nested navigation entry, dialog, or other distinct owner observes its own lifecycle;
 * it does not inherit its parent's allowed/paused state.
 */
@Composable
fun rememberAmbientAnimationActive(): Boolean {
    val gate = LocalAmbientMotionGate.current
    return if (gate != null && gate.owner === LocalLifecycleOwner.current) {
        gate.allowed
    } else {
        rememberObservedAmbientAnimationActive(readReducedMotion = gate?.readReducedMotion)
    }
}

@Composable
private fun rememberObservedAmbientAnimationActive(
    readReducedMotion: (() -> Boolean)? = null,
): Boolean {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val defaultReader = remember(context) {
        { readSystemReducedMotion(context) }
    }
    val currentReader by rememberUpdatedState(readReducedMotion ?: defaultReader)
    val lifecycle = lifecycleOwner.lifecycle

    var reducedMotion by remember(lifecycleOwner, context) {
        mutableStateOf(currentReader())
    }
    var lifecycleState by remember(lifecycleOwner) {
        mutableStateOf(lifecycle.currentState)
    }

    DisposableEffect(lifecycleOwner) {
        lifecycleState = lifecycle.currentState
        var isCatchingUp = true
        val observer = LifecycleEventObserver { _, event ->
            lifecycleState = lifecycle.currentState
            if (
                !isCatchingUp &&
                (event == Lifecycle.Event.ON_START || event == Lifecycle.Event.ON_RESUME)
            ) {
                reducedMotion = currentReader()
            }
        }
        lifecycle.addObserver(observer)
        isCatchingUp = false
        onDispose {
            lifecycle.removeObserver(observer)
        }
    }

    return isAmbientAnimationActive(
        reducedMotion = reducedMotion,
        lifecycleState = lifecycleState,
    )
}
