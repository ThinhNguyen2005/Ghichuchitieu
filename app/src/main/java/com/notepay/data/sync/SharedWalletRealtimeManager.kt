package com.notepay.data.sync

import android.content.Context
import com.notepay.data.local.LedgerAuthority
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.remote.supabase.LedgerActorTransport
import com.notepay.di.IoDispatcher
import com.notepay.worker.SharedWalletSyncWorker
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.jan.supabase.postgrest.query.filter.FilterOperator
import io.github.jan.supabase.realtime.PostgresAction
import io.github.jan.supabase.realtime.channel
import io.github.jan.supabase.realtime.postgresChangeFlow
import io.github.jan.supabase.realtime.realtime
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Realtime is an actor-bound invalidation, never a direct unverified local write.
 * Each subscription belongs to an exact immutable permit and pinned bearer.
 */
@Singleton
class SharedWalletRealtimeManager @Inject constructor(
    private val authority: LedgerAuthority,
    private val transport: LedgerActorTransport,
    private val database: NotePayDatabase,
    @param:ApplicationContext private val context: Context,
    @IoDispatcher ioDispatcher: CoroutineDispatcher,
) {
    private data class ChannelKey(val permit: LedgerAuthority.Permit, val remoteId: String)
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val mutex = Mutex()
    private val jobs = mutableMapOf<ChannelKey, Job>()

    suspend fun startForJoinedWallets() {
        val permit = authority.permit.value?.takeIf { it.actor != null } ?: run { stopAll(); return }
        val actor = checkNotNull(permit.actor)
        val ids = authority.transact(permit) {
            database.scopedLedgerDao().getOwnedWallets(actor.scopeKey)
                .filter { it.sharedRole in setOf("OWNER", "EDITOR", "VIEWER") }
                .mapNotNull { it.remoteId }.toSet()
        }
        mutex.withLock {
            val obsolete = jobs.keys.filter { it.permit !== permit || it.remoteId !in ids || jobs[it]?.isActive != true }
            for (key in obsolete) jobs.remove(key)?.cancelAndJoin()
            for (id in ids) {
                val key = ChannelKey(permit, id)
                if (key !in jobs) jobs[key] = scope.launch {
                    try {
                        transport.call(permit) { client ->
                            val channel = client.realtime.channel("shared-wallet-tx-$id")
                            val changes = channel.postgresChangeFlow<PostgresAction>(schema = "public") {
                                table = "shared_transactions"
                                filter("wallet_id", FilterOperator.EQ, id)
                            }
                            try {
                                coroutineScope {
                                    launch {
                                        changes.collect {
                                            // Use authenticated, scoped full pull to reconcile; don't infer a deletion from an event.
                                            authority.requireCurrent(permit)
                                            SharedWalletSyncWorker.enqueueOneTime(context)
                                        }
                                    }
                                    channel.subscribe(blockUntilSubscribed = true)
                                }
                            } finally {
                                withContext(NonCancellable) { client.realtime.removeChannel(channel) }
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Existing periodic worker will attempt verified sync; no stale direct write.
                    }
                }
            }
        }
    }

    suspend fun stopForWallet(walletRemoteId: String) {
        val permit = authority.permit.value ?: return
        mutex.withLock { jobs.remove(ChannelKey(permit, walletRemoteId))?.cancelAndJoin() }
    }

    suspend fun stopAll() {
        mutex.withLock {
            val old = jobs.values.toList()
            jobs.clear()
            for (job in old) job.cancelAndJoin()
        }
    }
}
