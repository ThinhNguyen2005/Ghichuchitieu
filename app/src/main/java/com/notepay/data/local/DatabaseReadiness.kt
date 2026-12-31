package com.notepay.data.local

import com.notepay.di.IoDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Process-wide opening/migration gate. A blocked database is never treated as
 * empty. Only an explicit user retry may repeat a failed migration in-process.
 * Room owns transaction rollback; this gate does not reset, copy or edit files.
 */
@Singleton
class DatabaseReadiness @Inject constructor(
    private val database: NotePayDatabase,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val ledgerAuthority: LedgerAuthority,
) {
    private enum class State { UNKNOWN, READY, BLOCKED }

    private val mutex = Mutex()
    private val processScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private var state = State.UNKNOWN
    private var inFlight: Deferred<Boolean>? = null

    suspend fun ensureReady(retry: Boolean = false): Boolean {
        val probe = mutex.withLock {
            if (state == State.READY) return true
            inFlight?.let { return@withLock it }
            if (state == State.BLOCKED && !retry) return false
            // A short-lived receiver or rotated Activity can stop waiting without
            // cancelling the shared Room migration attempt or starting a duplicate.
            processScope.async(start = CoroutineStart.LAZY) { openDatabase() }.also {
                inFlight = it
                it.start()
            }
        }
        return probe.await()
    }

    private suspend fun openDatabase(): Boolean {
        val ready = try {
            database.openHelper.writableDatabase
            // A recovery marker can keep finance unavailable even while storage is open.
            // Recovery uses the separate exclusive admission path.
            try { ledgerAuthority.initializeLocalIfClosed() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* durable or auth boundary remains closed */ }
            true
        } catch (cancelled: CancellationException) {
            mutex.withLock { inFlight = null }
            throw cancelled
        } catch (_: Exception) {
            // Do not log exception message, SQL, file paths or financial data.
            false
        }
        mutex.withLock {
            state = if (ready) State.READY else State.BLOCKED
            inFlight = null
        }
        return ready
    }
}
