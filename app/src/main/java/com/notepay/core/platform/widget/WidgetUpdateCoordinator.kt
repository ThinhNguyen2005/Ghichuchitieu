package com.notepay.core.platform.widget

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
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
 * cannot overwrite newer commits, each coordinated refresh shares one cooperative timeout deadline,
 * cancellation propagates cleanly via cancellable locks (not a hard Binder deadline), and BroadcastReceiver pending results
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
    // Retain demand across failed/timeout attempts until successful redaction or a current unhide.
    private val pendingMasks = mutableMapOf<WidgetKey, Long>()
    private val commitMutexes = ConcurrentHashMap<WidgetKey, Mutex>()

    suspend fun <T : Any> runUpdate(
        kind: WidgetKind,
        widgetIds: IntArray,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        fetch: suspend () -> T,
        commit: suspend (widgetId: Int, data: T) -> Unit,
    ): UpdateResult {
        if (widgetIds.isEmpty()) return UpdateResult.SKIPPED
        val uniqueIds = widgetIds.distinct()
        val tokens = claimTokens(kind, uniqueIds)

        return try {
            withTimeoutOrNull(timeoutMs) {
                val data = fetch()
                val committedCount = commitIfCurrent(kind, tokens, data, commit)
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
     * The preference is persisted by DataStore. On process restart, every refresh checks it
     * before domain reads. An explicit hide and hidden refreshes retain per-key redaction demand
     * in memory across cooperative timeouts and errors, with a bounded retry budget.
     */
    suspend fun <T : Any> runPrivacyAwareUpdate(
        kind: WidgetKind,
        widgetIds: IntArray,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        readHidden: suspend () -> Boolean,
        maskedData: () -> T,
        fetch: suspend (Boolean) -> T,
        commit: suspend (Int, T) -> Unit,
    ): UpdateResult {
        if (widgetIds.isEmpty()) return UpdateResult.SKIPPED
        val tokens = claimTokens(kind, widgetIds.distinct())
        return try {
            // One cooperative deadline for the preference, redaction retries and domain commit.
            // A synchronous framework/Binder call already in progress cannot be preempted.
            withTimeoutOrNull(timeoutMs) {
                var privacyFailure: UpdateResult? = null
                val privacyReadBudget = minOf((timeoutMs / 2).coerceAtLeast(1L), PRIVACY_READ_TIMEOUT_MS)
                val hidden = try {
                    withTimeoutOrNull(privacyReadBudget) { readHidden() }
                        ?: true.also { privacyFailure = UpdateResult.TIMED_OUT }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    true.also { privacyFailure = UpdateResult.FAILED }
                }
                if (hidden) {
                    rememberMaskDemand(kind, tokens)
                    val masked = publishPendingMasks(kind, tokens.keys, maskedData, commit, timeoutMs)
                    if (masked != UpdateResult.COMMITTED) return@withTimeoutOrNull masked
                } else {
                    synchronized(stateLock) {
                        tokens.forEach { (id, generation) ->
                            val key = WidgetKey(kind, id)
                            if (latestGenerations[key] == generation) pendingMasks.remove(key)
                        }
                    }
                }
                privacyFailure?.let { return@withTimeoutOrNull it }
                val data = fetch(hidden)
                if (commitIfCurrent(kind, tokens, data, commit) > 0) UpdateResult.COMMITTED else UpdateResult.STALE_DROPPED
            } ?: UpdateResult.TIMED_OUT
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            UpdateResult.FAILED
        }
    }

    suspend fun <T : Any> publishPrivacyMask(
        kind: WidgetKind,
        widgetIds: IntArray,
        maskedData: () -> T,
        commit: suspend (Int, T) -> Unit,
    ): UpdateResult {
        if (widgetIds.isEmpty()) return UpdateResult.SKIPPED
        val tokens = claimTokens(kind, widgetIds.distinct())
        rememberMaskDemand(kind, tokens)
        return publishPendingMasks(kind, tokens.keys, maskedData, commit, DEFAULT_TIMEOUT_MS)
    }

    private fun rememberMaskDemand(kind: WidgetKind, tokens: Map<Int, Long>) = synchronized(stateLock) {
        tokens.forEach { (id, generation) ->
            val key = WidgetKey(kind, id)
            if (latestGenerations[key] == generation) pendingMasks[key] = generation
        }
    }

    private suspend fun <T : Any> publishPendingMasks(
        kind: WidgetKind,
        ids: Set<Int>,
        maskedData: () -> T,
        commit: suspend (Int, T) -> Unit,
        timeoutMs: Long,
    ): UpdateResult = coroutineScope {
        val results = ids.map { id ->
            async { publishPendingMask(WidgetKey(kind, id), maskedData, commit, timeoutMs) }
        }.awaitAll()
        results.firstOrNull { it != UpdateResult.COMMITTED } ?: UpdateResult.COMMITTED
    }

    private suspend fun <T : Any> publishPendingMask(
        key: WidgetKey,
        maskedData: () -> T,
        commit: suspend (Int, T) -> Unit,
        timeoutMs: Long,
    ): UpdateResult {
        val mutex = commitMutexes.getOrPut(key) { Mutex() }
        var failure = UpdateResult.FAILED
        repeat(MASK_ATTEMPTS) { attempt ->
            if (attempt > 0) delay(MASK_RETRY_DELAY_MS * attempt)
            val result = try {
                withTimeoutOrNull(minOf(timeoutMs, MASK_ATTEMPT_TIMEOUT_MS)) {
                    mutex.withLock {
                        currentCoroutineContext().ensureActive()
                        val demand = synchronized(stateLock) { pendingMasks[key] }
                        if (demand != null) {
                            commit(key.widgetId, maskedData())
                            synchronized(stateLock) {
                                if (pendingMasks[key] == demand) pendingMasks.remove(key)
                            }
                        }
                    }
                    UpdateResult.COMMITTED
                } ?: UpdateResult.TIMED_OUT
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                UpdateResult.FAILED
            }
            if (result != UpdateResult.COMMITTED) failure = result
            if (synchronized(stateLock) { !pendingMasks.containsKey(key) }) return UpdateResult.COMMITTED
        }
        return failure
    }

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
                    latestGenerations[key] == token && !pendingMasks.containsKey(key)
                }
                if (isCurrent) {
                    commit(widgetId, data)
                    committedCount++
                }
            }
        }
        return committedCount
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 8_000L
        private const val PRIVACY_READ_TIMEOUT_MS = 1_000L
        private const val MASK_ATTEMPT_TIMEOUT_MS = 2_000L
        private const val MASK_ATTEMPTS = 3
        private const val MASK_RETRY_DELAY_MS = 150L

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
