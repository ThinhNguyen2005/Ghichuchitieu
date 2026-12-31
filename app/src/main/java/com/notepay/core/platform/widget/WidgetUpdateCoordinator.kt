package com.notepay.core.platform.widget

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Coordinates asynchronous widget refreshes per widget kind and ID so older, slower snapshots
 * cannot overwrite newer commits, every update (fetch and commit) shares one timeout deadline,
 * cancellation propagates cleanly via cancellable locks, and BroadcastReceiver pending results
 * finish exactly once.
 */
internal class WidgetUpdateCoordinator {

    enum class WidgetKind {
        SPENT_GLANCE,
        DAILY_PULSE,
    }

    enum class UpdateResult {
        SKIPPED,
        COMMITTED,
        STALE_DROPPED,
        TIMED_OUT,
        FAILED,
    }

    private data class WidgetKey(
        val kind: WidgetKind,
        val widgetId: Int,
    )

    private val stateLock = Any()
    private var nextGeneration = 0L
    private val latestGenerations = mutableMapOf<WidgetKey, Long>()
    private val commitMutexes = ConcurrentHashMap<WidgetKey, Mutex>()

    suspend fun <T : Any> runUpdate(
        kind: WidgetKind,
        widgetIds: IntArray,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        privacyMask: Boolean = false,
        fetch: suspend () -> T,
        commit: suspend (widgetId: Int, data: T) -> Unit,
    ): UpdateResult {
        if (widgetIds.isEmpty()) return UpdateResult.SKIPPED
        val uniqueIds = widgetIds.distinct()
        val tokens = claimTokens(kind, uniqueIds)

        return try {
            withTimeoutOrNull(timeoutMs) {
                val data = fetch()
                val committedCount = commitIfCurrent(kind, tokens, data, privacyMask, commit)
                if (committedCount > 0) UpdateResult.COMMITTED else UpdateResult.STALE_DROPPED
            } ?: UpdateResult.TIMED_OUT
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Keep widget updates resilient against transient IO or resource errors.
            UpdateResult.FAILED
        }
    }

    /**
     * Invalidates already-running fetches and publishes a prebuilt, non-sensitive placeholder
     * under the same per-widget commit mutex. A newer ordinary refresh must not suppress this
     * redaction; it can fail after claiming a new generation.
     */
    suspend fun <T : Any> publishPrivacyMask(
        kind: WidgetKind,
        widgetIds: IntArray,
        maskedData: T,
        commit: suspend (widgetId: Int, data: T) -> Unit,
    ): UpdateResult = runUpdate(kind, widgetIds, privacyMask = true, fetch = { maskedData }, commit = commit)

    private fun claimTokens(
        kind: WidgetKind,
        widgetIds: List<Int>,
    ): Map<Int, Long> = synchronized(stateLock) {
        widgetIds.associateWith { widgetId ->
            val key = WidgetKey(kind, widgetId)
            val generation = ++nextGeneration
            latestGenerations[key] = generation
            generation
        }
    }

    private suspend fun <T : Any> commitIfCurrent(
        kind: WidgetKind,
        tokens: Map<Int, Long>,
        data: T,
        privacyMask: Boolean,
        commit: suspend (widgetId: Int, data: T) -> Unit,
    ): Int {
        var committedCount = 0
        for ((widgetId, token) in tokens) {
            currentCoroutineContext().ensureActive()
            val key = WidgetKey(kind, widgetId)
            val mutex = commitMutexes.getOrPut(key) { Mutex() }
            mutex.withLock {
                currentCoroutineContext().ensureActive()
                val isCurrent = synchronized(stateLock) {
                    latestGenerations[key] == token
                }
                if (isCurrent || privacyMask) {
                    commit(widgetId, data)
                    committedCount++
                }
            }
        }
        return committedCount
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 8_000L

        val shared: WidgetUpdateCoordinator = WidgetUpdateCoordinator()

        /**
         * Launches a bounded widget receiver update and guarantees [onFinish] is called exactly
         * once across success, exception, timeout, and cancellation (including pre-start cancel).
         */
        fun launchReceiverUpdate(
            scope: CoroutineScope,
            onFinish: () -> Unit,
            timeoutMs: Long = DEFAULT_TIMEOUT_MS,
            block: suspend () -> Unit,
        ): Job {
            val finished = AtomicBoolean(false)
            val finishOnce = {
                if (finished.compareAndSet(false, true)) {
                    try {
                        onFinish()
                    } catch (_: IllegalStateException) {
                        // Framework may already have finished the broadcast result.
                    }
                }
            }
            if (!scope.isActive) {
                finishOnce()
                return Job().apply { cancel() }
            }
            return try {
                val job = scope.launch {
                    try {
                        withTimeoutOrNull(timeoutMs) {
                            block()
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Keep widget receiver resilient if timeout or widget update fails.
                    } finally {
                        finishOnce()
                    }
                }
                job.invokeOnCompletion { finishOnce() }
                if (job.isCancelled) {
                    finishOnce()
                }
                job
            } catch (error: Throwable) {
                finishOnce()
                throw error
            }
        }
    }
}
