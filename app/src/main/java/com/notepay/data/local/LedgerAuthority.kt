package com.notepay.data.local

import androidx.room.withTransaction
import com.notepay.di.IoDispatcher
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

/**
 * Staged single-process ledger gate. Nothing is admitted before durable IDLE.
 * The financial repository adapter must still validate wallet membership and
 * graph-scoped writes inside each transaction. This is not a migration registration.
 */
@Singleton
class LedgerAuthority @Inject constructor(
    private val database: NotePayDatabase,
    @IoDispatcher private val dispatcher: CoroutineDispatcher,
) {
    internal class VerifiedActor(val subject: UUID, internal val bearer: String) {
        val scopeKey: String get() = "ACCOUNT:$subject"
        override fun toString(): String = "VerifiedActor(redacted)"
    }

    class Boundary internal constructor()
    class Permit internal constructor(
        internal val boundary: Boundary,
        val epoch: String,
        internal val actor: VerifiedActor?,
    ) {
        val accountScope: String? get() = actor?.scopeKey
        override fun toString(): String = "LedgerPermit(redacted)"
    }

    private class MutationOrigin(val authority: LedgerAuthority, val permit: Permit) :
        AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<MutationOrigin>
    }

    /** Persisted drafts may reacquire a permit only for the same durable epoch and exact active scope. */
    fun permitForOrigin(epoch: String, accountScope: String?): Permit? =
        permit.value?.takeIf { it.epoch==epoch && it.accountScope==accountScope }

    /** Deferred user actions carry the original permit, never recapture a numeric ID after restore. */
    suspend fun <T> withOrigin(lease: Permit, action: suspend () -> T): T {
        val existing=coroutineContext[MutationOrigin]
        if (existing!=null && (existing.authority!==this || existing.permit!==lease))
            throw com.notepay.domain.model.StaleLedgerDraftException()
        requireOriginCurrent(lease)
        return withContext(MutationOrigin(this,lease)) { action() }
    }

    private fun requireOriginCurrent(lease: Permit) {
        if (permit.value!==lease) throw com.notepay.domain.model.StaleLedgerDraftException()
    }

    private suspend fun checkOrigin(lease: Permit) {
        val origin=coroutineContext[MutationOrigin] ?: return
        if (origin.authority!==this || origin.permit!==lease) throw com.notepay.domain.model.StaleLedgerDraftException()
        requireOriginCurrent(lease)
    }

    private class TransactionContext(val authority: LedgerAuthority, val permit: Permit) :
        AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<TransactionContext>
    }

    internal suspend fun transactionPermit(): Permit {
        val active = coroutineContext[TransactionContext]
        check(active?.authority === this) { "Ledger operation requires transaction permit" }
        return checkNotNull(active).permit.also(::requireCurrent)
    }

    private val monitor = Any()
    private val commitMutex = Mutex()
    private val transitionMutex = Mutex()
    private val requests = linkedSetOf<Job>()
    private val processScope = CoroutineScope(SupervisorJob() + dispatcher)
    private val initialBoundary = Boundary()
    private var boundary = initialBoundary
    private val mutablePermit = MutableStateFlow<Permit?>(null)
    val permit = mutablePermit.asStateFlow()

    /** Close admission before a new identity/restore boundary and cancel old actor requests. */
    fun beginBoundary(): Boundary = beginBoundary(null)

    private fun beginBoundary(origin: Permit?): Boundary {
        val (next, jobs) = synchronized(monitor) {
            if (origin != null && mutablePermit.value !== origin)
                throw com.notepay.domain.model.StaleLedgerDraftException()
            boundary = Boundary()
            mutablePermit.value = null
            boundary to requests.toList()
        }
        jobs.forEach { it.cancel() }
        return next
    }

    private fun checkBoundary(expected: Boundary) {
        synchronized(monitor) { check(boundary === expected) { "Ledger generation changed" } }
    }

    private suspend fun drain(expected: Boundary) {
        val snapshot = synchronized(monitor) {
            check(boundary === expected) { "Ledger generation changed" }
            requests.toList()
        }
        snapshot.forEach { it.cancel() }
        // The actor jobs are real IO work. Keep the timeout on the same
        // dispatcher, not the UI caller's scheduler (including virtual test time).
        withContext(dispatcher) { withTimeout(DRAIN_TIMEOUT_MS) { snapshot.joinAll() } }
        checkBoundary(expected)
    }

    /**
     * Called by explicit startup / verified auth boundary adapter only. Actor
     * proof must match the current token subject and freshly verified roles.
     * If cancelled or superseded, leave admission closed.
     */
    internal suspend fun open(
        expected: Boundary, actor: VerifiedActor? = null, installMemberships: suspend () -> Unit = {},
    ): Permit = transitionMutex.withLock {
        drain(expected)
        openUnderTransition(expected, actor, installMemberships)
    }

    internal suspend fun initializeLocalIfClosed() {
        val expected = synchronized(monitor) {
            if (mutablePermit.value != null || boundary !== initialBoundary) return
            boundary
        }
        transitionMutex.withLock {
            if (synchronized(monitor) { mutablePermit.value == null && boundary === expected }) {
                drain(expected)
                openUnderTransition(expected, actor = null)
            }
        }
    }

    private suspend fun openUnderTransition(
        expected: Boundary, actor: VerifiedActor?, installMemberships: suspend () -> Unit = {},
    ): Permit = commitMutex.withLock {
        val row = database.withTransaction {
            checkBoundary(expected)
            val control = checkNotNull(database.ledgerControlDao().read())
            check(control.phase == "IDLE" && control.epoch.isNotBlank() && control.restoreId == null &&
                control.settingsPayload == null && control.failureCode == null) { "Ledger recovery pending" }
            installMemberships()
            checkBoundary(expected)
            control
        }
        synchronized(monitor) {
            check(boundary === expected && requests.isEmpty() && mutablePermit.value == null)
            Permit(expected, row.epoch, actor).also { mutablePermit.value = it }
        }
    }

    internal fun requireCurrent(lease: Permit) {
        synchronized(monitor) {
            check(mutablePermit.value === lease && boundary === lease.boundary) {
                "Ledger permit expired"
            }
        }
    }

    internal fun publishIfCurrent(lease: Permit, publish: () -> Unit): Boolean =
        synchronized(monitor) {
            if (mutablePermit.value !== lease || boundary !== lease.boundary) return@synchronized false
            // In-memory, nonblocking publication only; no external calls or DB access here.
            publish()
            true
        }

    internal suspend fun <T> transact(lease: Permit, action: suspend () -> T): T {
        checkOrigin(lease)
        val active = coroutineContext[TransactionContext]
        if (active != null) {
            check(active.authority === this && active.permit === lease) { "Nested ledger permit mismatch" }
            requireCurrent(lease)
            return action().also { requireCurrent(lease) }
        }
        return commitMutex.withLock {
            requireCurrent(lease)
            database.withTransaction {
                val row = checkNotNull(database.ledgerControlDao().read())
                check(row.phase == "IDLE" && row.epoch == lease.epoch && row.restoreId == null &&
                    row.settingsPayload == null && row.failureCode == null)
                requireCurrent(lease)
                withContext(TransactionContext(this@LedgerAuthority, lease)) {
                    action().also { requireCurrent(lease) }
                }
            }
        }
    }

    internal suspend fun <T> dispatch(lease: Permit, action: suspend (VerifiedActor) -> T): T {
        checkOrigin(lease)
        check(coroutineContext[TransactionContext] == null) { "Network is forbidden in ledger transaction" }
        val actor = checkNotNull(lease.actor)
        val result = synchronized(monitor) {
            requireCurrent(lease)
            processScope.async(start = CoroutineStart.LAZY) {
                requireCurrent(lease)
                action(actor)
            }.also { child ->
                requests += child
                child.invokeOnCompletion {
                    synchronized(monitor) { requests.remove(child) }
                }
            }
        }
        result.start()
        return try {
            result.await().also { requireCurrent(lease) }
        } finally {
            result.cancel()
        }
    }

    /** Local settings external to Room are serialized with restore. Origin is checked before the side effect. */
    internal suspend fun <T> mutateLocalSettings(action: suspend () -> T): T {
        val lease = checkNotNull(permit.value) { "Ledger unavailable" }
        checkOrigin(lease)
        return commitMutex.withLock {
            requireCurrent(lease)
            val control = checkNotNull(database.ledgerControlDao().read())
            check(control.phase == "IDLE" && control.epoch == lease.epoch && control.restoreId == null &&
                control.settingsPayload == null && control.failureCode == null)
            action().also { requireCurrent(lease) }
        }
    }

    /** Snapshot-only portable export: serialize against restore and ledger commits without rotating a valid identity. */
    suspend fun <T> withPortableReadExclusive(block: suspend () -> T): T =
        transitionMutex.withLock {
            val lease = checkNotNull(permit.value) { "Ledger unavailable" }
            checkOrigin(lease)
            commitMutex.withLock {
                requireCurrent(lease)
                val control=checkNotNull(database.ledgerControlDao().read())
                check(control.phase=="IDLE" && control.epoch==lease.epoch && control.restoreId==null &&
                    control.settingsPayload==null && control.failureCode==null)
                block().also { requireCurrent(lease) }
            }
        }

    /**
     * Restore owns its Room replacement transaction and durable marker CAS.
     * Do not call [transact] from this block. It must not call network or actor jobs.
     * Reopening after successful recovery is LOCAL-only; auth must prove a fresh actor.
     */
    suspend fun <T> withRestoreExclusive(block: suspend () -> T): T = transitionMutex.withLock {
        val origin = coroutineContext[MutationOrigin]
        if (origin != null && origin.authority !== this) throw com.notepay.domain.model.StaleLedgerDraftException()
        val expected = beginBoundary(origin?.permit)
        drain(expected)
        try {
            commitMutex.withLock {
                checkBoundary(expected)
                block()
            }
        } finally {
            // A safe pre-commit refusal must not strand the user's personal offline data.
            // Preserve the original exception on failure; unknown marker stays closed.
            withContext(NonCancellable + dispatcher) {
                try {
                    // Bound the actual Room reopen on the IO dispatcher. A
                    // caller's virtual/main clock cannot race ahead of storage.
                    withTimeout(DRAIN_TIMEOUT_MS) {
                        if (synchronized(monitor) { boundary === expected }) {
                            openUnderTransition(expected, actor = null)
                        }
                    }
                } catch (_: Exception) {
                    // Storage uncertainty/pending marker/new generation: fail closed.
                }
            }
        }
    }

    companion object {
        private const val DRAIN_TIMEOUT_MS = 30_000L
    }
}
