package com.notepay.data.remote.supabase

import com.notepay.data.local.LedgerAuthority
import com.notepay.data.sync.OwnedSharedLedger
import io.github.jan.supabase.auth.auth
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Open shared cache only after server-verified exact bearer, bound identity, and membership snapshot. */
@Singleton
class LedgerAuthCoordinator @Inject constructor(
    private val authority: LedgerAuthority,
    private val clients: SupabaseClientProvider,
    private val sessions: EncryptedSupabaseSessionManager,
    private val transport: LedgerActorTransport,
    private val ledger: OwnedSharedLedger,
) {
    val permit get() = authority.permit

    fun closeAdmission(): LedgerAuthority.Boundary = authority.beginBoundary()

    /** No cloud calls and no new boundary. [LedgerAuthority.open] rejects a stale boundary
     * or pending durable restore before publishing LOCAL admission. */
    internal suspend fun recoverLocalIfCurrent(
        expected: LedgerAuthority.Boundary,
        stillSelected: () -> Boolean,
    ) {
        if (!stillSelected()) return
        authority.open(expected, actor = null) { check(stillSelected()) }
    }

    suspend fun clearBindingAndSession() {
        sessions.clearAccountBinding()
        try {
            clients.client?.auth?.clearSession()
        } finally {
            sessions.deleteSession()
        }
    }

    suspend fun restoreBound(
        expected: LedgerAuthority.Boundary, firebaseUid: String?, stillSelected: () -> Boolean,
    ) {
        try {
            if (!stillSelected()) return
            if (firebaseUid == null) return authority.open(expected).let { }
            val owner = sessions.getBoundOwner(firebaseUid)?.let(UUID::fromString)
                ?: return authority.open(expected).let { }
            installActor(expected, owner, stillSelected)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Personal offline data remains available; shared cache stays preserved but unadmitted.
            try { if (stillSelected()) authority.open(expected) } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) { /* recovery/superseded boundary stays closed */ }
        }
    }

    /** Called exclusively after Firebase Google bridge and Supabase IDToken sign-in both succeeded. */
    suspend fun bindFreshBridge(expected: LedgerAuthority.Boundary, firebaseUid: String, stillSelected: () -> Boolean) {
        val sdk = checkNotNull(clients.client).auth
        sdk.awaitInitialization()
        val captured = checkNotNull(sdk.currentSessionOrNull())
        val subject = UUID.fromString(checkNotNull(captured.user?.id))
        check(stillSelected())
        val actor = transport.verifyExactBearer(captured.accessToken, subject)
        check(stillSelected() && sdk.currentSessionOrNull()?.accessToken == captured.accessToken)
        sessions.bindAccounts(firebaseUid, actor.subject.toString())
        installActor(expected, subject, stillSelected)
    }

    private suspend fun installActor(
        expected: LedgerAuthority.Boundary, subject: UUID, stillSelected: () -> Boolean,
    ) {
        val sdk = checkNotNull(clients.client).auth
        sdk.awaitInitialization()
        val session = checkNotNull(sdk.currentSessionOrNull())
        val actor = transport.verifyExactBearer(session.accessToken, subject)
        check(stillSelected() && sdk.currentSessionOrNull()?.accessToken == session.accessToken)
        val pinned = clients.newActorClient(actor.bearer)
        val memberships = try { ledger.fetchMemberships(pinned, actor.subject) }
        finally { withContext(NonCancellable) { pinned.close() } }
        authority.open(expected, actor) {
            check(stillSelected() && sdk.currentSessionOrNull()?.accessToken == session.accessToken)
            ledger.installVerifiedMemberships(actor.scopeKey, memberships)
        }
    }
}
