package com.notepay.data.remote.supabase

import com.notepay.data.local.LedgerAuthority
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.auth.auth
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Staged actor-bound transport. Used only after the calling auth coordinator
 * proves a Firebase selection/Supabase subject pairing from successful bridge
 * or encrypted previously verified binding; no ambient SDK token fallback.
 */
@Singleton
class LedgerActorTransport @Inject constructor(
    private val clients: SupabaseClientProvider,
    private val authority: LedgerAuthority,
) {
    internal suspend fun verifyExactBearer(
        capturedBearer: String,
        boundSubject: UUID,
    ): LedgerAuthority.VerifiedActor {
        require(capturedBearer.isNotBlank())
        val auth = checkNotNull(clients.client).auth
        val server = auth.retrieveUser(capturedBearer)
        check(UUID.fromString(server.id) == boundSubject) { "Actor binding mismatch" }
        return LedgerAuthority.VerifiedActor(boundSubject, capturedBearer)
    }

    internal suspend fun <T> call(
        permit: LedgerAuthority.Permit,
        operation: suspend (SupabaseClient) -> T,
    ): T = authority.dispatch(permit) { actor ->
        val client = clients.newActorClient(actor.bearer)
        try {
            operation(client)
        } finally {
            withContext(NonCancellable) { client.close() }
        }
    }
}
