package com.notepay.core.platform.widget

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * Shared supervised IO scope for widget updates, enforcing a timeout on every launched task so
 * slow database or Flow queries cannot leak dangling coroutines.
 */
internal object WidgetCoroutineScopes {
    const val DEFAULT_UPDATE_TIMEOUT_MS = 8_000L

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun launchBounded(
        timeoutMs: Long = DEFAULT_UPDATE_TIMEOUT_MS,
        block: suspend () -> Unit,
    ) {
        ioScope.launch {
            try {
                withTimeout(timeoutMs) {
                    block()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Keep widget updates resilient against transient IO or timeout errors
            }
        }
    }
}
