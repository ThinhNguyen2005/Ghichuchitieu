package com.notepay.data.repository

import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.LedgerAuthority
import com.notepay.data.remote.supabase.LedgerActorTransport
import com.notepay.data.sync.OwnedSharedLedger
import com.notepay.data.sync.OwnedOutboxCommit
import com.notepay.data.mapper.WalletMapper
import com.notepay.data.remote.supabase.SupabaseClientProvider
import com.notepay.data.remote.supabase.dto.CreateSharedWalletInsertDto
import com.notepay.data.remote.supabase.dto.CreateSharedWalletInviteDto
import com.notepay.data.remote.supabase.dto.JoinSharedWalletRpcResult
import com.notepay.data.remote.supabase.dto.RemoteSharedWalletDto
import com.notepay.data.remote.supabase.dto.RemoteSharedWalletInviteDto
import com.notepay.data.remote.supabase.dto.RemoteSharedWalletMemberDto
import com.notepay.data.remote.supabase.dto.UpdateSharedWalletMemberDto
import com.notepay.data.sync.SharedWalletRealtimeManager
import com.notepay.data.sync.normalizeSharedWalletSyncError
import com.notepay.di.IoDispatcher
import com.notepay.domain.model.AccountNature
import com.notepay.domain.model.SharedWalletInvite
import com.notepay.domain.model.SharedWalletMember
import com.notepay.domain.model.SharedWalletRole
import com.notepay.domain.model.SyncStatus
import com.notepay.domain.model.SyncSummary
import com.notepay.domain.model.Wallet
import com.notepay.domain.model.WalletPurpose
import com.notepay.domain.model.WalletType
import com.notepay.domain.money.Money
import com.notepay.domain.repository.SharedWalletRepository
import com.notepay.domain.shared.SharedWalletSessionRequiredException
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.postgrest.postgrest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.SecureRandom
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Instant

@Singleton
@Suppress("LongParameterList")
class SharedWalletRepositoryImpl @Inject constructor(
    private val clientProvider: SupabaseClientProvider,
    private val authority: LedgerAuthority,
    private val transport: LedgerActorTransport,
    private val owned: OwnedSharedLedger,
    private val commit: OwnedOutboxCommit,
    private val realtimeManager: SharedWalletRealtimeManager,
    private val walletMapper: WalletMapper,
    private val database: NotePayDatabase,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : SharedWalletRepository {
    private val cycles = Mutex()

    override val isCloudConfigured: Boolean
        get() = clientProvider.isConfigured

    override fun currentUserId(): String? = authority.permit.value?.actor?.subject?.toString()

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun observePendingSyncCount(): Flow<Int> = authority.permit.flatMapLatest { permit ->
        val scope = permit?.accountScope
        if (scope == null) flowOf(0) else database.scopedLedgerDao().observeOwnedPendingCount(scope)
            .transform { count -> if (authority.permit.value === permit) emit(count) }
    }.buffer(0)

    override suspend fun createSharedWallet(
        name: String,
        currencyCode: String,
        monthlyBudgetMinor: Long?,
    ): Result<Wallet> = executeCloudCall { client, permit ->
        val trimmedName = name.trim().take(Wallet.MAX_NAME_LENGTH)
        require(trimmedName.isNotEmpty()) { "Shared wallet name cannot be blank" }

        val insertDto = CreateSharedWalletInsertDto(
            name = trimmedName,
            currency = currencyCode.ifBlank { "VND" },
            purpose = WalletPurpose.SHARED.name,
            monthlyBudgetMinor = monthlyBudgetMinor?.takeIf { it > 0L },
        )
        val remoteWallet = client.postgrest["shared_wallets"]
            .insert(insertDto) { select() }
            .decodeSingle<RemoteSharedWalletDto>()

        require(remoteWallet.createdBy == checkNotNull(permit.actor).subject.toString())
        authority.transact(permit) {
            walletMapper.toDomain(owned.upsertMembershipInTransaction(
                checkNotNull(permit.accountScope), OwnedSharedLedger.Membership(remoteWallet, SharedWalletRole.OWNER),
            ))
        }
    }

    override suspend fun joinWalletByCode(
        inviteCode: String,
        displayName: String,
    ): Result<Wallet> = executeCloudCall { client, permit ->
        val normalizedCode = inviteCode.trim().uppercase()
        require(normalizedCode.length >= MIN_INVITE_CODE_LENGTH) { "Invalid invite code" }

        // Blank delegates to the server's auth.uid()-bound member profile, never ambient Firebase.
        val resolvedDisplayName = displayName.trim()
        val joined = client.postgrest.rpc(
            function = "join_shared_wallet",
            parameters = buildJsonObject {
                put("invite_code", normalizedCode)
                put("p_display_name", resolvedDisplayName)
            },
        ).decodeSingle<JoinSharedWalletRpcResult>()

        val role = checkNotNull(SharedWalletRole.fromString(joined.role))
        val remote = client.postgrest["shared_wallets"].select {
            filter { eq("id", joined.walletId) }
        }.decodeList<RemoteSharedWalletDto>().single()
        require(remote.id == joined.walletId)
        val wallet = authority.transact(permit) {
            owned.upsertMembershipInTransaction(checkNotNull(permit.accountScope), OwnedSharedLedger.Membership(remote, role))
        }
        owned.pullTransactions(client, permit, wallet)
        walletMapper.toDomain(wallet)
    }

    override suspend fun getMembers(walletRemoteId: String): Result<List<SharedWalletMember>> =
        executeCloudCall { client, _ ->
                val rows = client.postgrest["shared_wallet_members"]
                .select { filter { eq("wallet_id", walletRemoteId) } }
                .decodeList<RemoteSharedWalletMemberDto>()
            rows.map { dto ->
                SharedWalletMember(
                    walletRemoteId = dto.walletId,
                    userId = dto.userId,
                    displayName = dto.displayName.ifBlank { dto.userId.take(8) },
                    role = SharedWalletRole.fromString(dto.role) ?: SharedWalletRole.VIEWER,
                    spendingLimitMinor = dto.spendingLimitMinor,
                    joinedAtEpochMs = parseEpochMsOrZero(dto.joinedAt),
                )
            }
        }

    override suspend fun updateMember(
        walletRemoteId: String,
        userId: String,
        role: SharedWalletRole,
        spendingLimitMinor: Long?,
    ): Result<Unit> = executeCloudCall { client, _ ->
        require(role != SharedWalletRole.OWNER) { "Cannot transfer OWNER role via member edit" }
        client.postgrest["shared_wallet_members"]
            .update(
                UpdateSharedWalletMemberDto(
                    role = role.name,
                    spendingLimitMinor = spendingLimitMinor?.takeIf { it >= 0L },
                ),
            ) {
                filter {
                    eq("wallet_id", walletRemoteId)
                    eq("user_id", userId)
                }
            }
        Unit
    }

    override suspend fun removeMember(walletRemoteId: String, userId: String): Result<Unit> =
        executeCloudCall { client, _ ->
                client.postgrest["shared_wallet_members"]
                .delete {
                    filter {
                        eq("wallet_id", walletRemoteId)
                        eq("user_id", userId)
                    }
                }
            Unit
        }

    override suspend fun createInvite(
        walletRemoteId: String,
        role: SharedWalletRole,
        expiresInHours: Int,
        maxUses: Int,
    ): Result<SharedWalletInvite> = executeCloudCall { client, _ ->
        val safeRole = if (role == SharedWalletRole.EDITOR) SharedWalletRole.EDITOR else SharedWalletRole.VIEWER
        val expiresMs = System.currentTimeMillis() + expiresInHours.coerceIn(1, MAX_INVITE_HOURS) * MILLIS_PER_HOUR
        val dto = CreateSharedWalletInviteDto(
            code = generateInviteCode(),
            walletId = walletRemoteId,
            role = safeRole.name,
            expiresAt = Instant.fromEpochMilliseconds(expiresMs).toString(),
            maxUses = maxUses.coerceIn(1, MAX_INVITE_USES),
        )
        val created = client.postgrest["shared_wallet_invites"]
            .insert(dto) { select() }
            .decodeSingle<RemoteSharedWalletInviteDto>()
        created.toDomain()
    }

    override suspend fun listInvites(walletRemoteId: String): Result<List<SharedWalletInvite>> =
        executeCloudCall { client, _ ->
                client.postgrest["shared_wallet_invites"]
                .select { filter { eq("wallet_id", walletRemoteId) } }
                .decodeList<RemoteSharedWalletInviteDto>()
                .filter { it.revokedAt == null }
                .map { it.toDomain() }
        }

    override suspend fun revokeInvite(code: String): Result<Unit> = executeCloudCall { client, _ ->
        client.postgrest["shared_wallet_invites"]
            .update(mapOf("revoked_at" to Instant.fromEpochMilliseconds(System.currentTimeMillis()).toString())) {
                filter { eq("code", code) }
            }
        Unit
    }

    override suspend fun syncAllSharedWallets(): Result<SyncSummary> = cycles.withLock {
        executeCloudCall { client, permit ->
            val actor = checkNotNull(permit.actor)
            val memberships = owned.fetchMemberships(client, actor.subject)
            val wallets = owned.commitMemberships(permit, memberships)
            realtimeManager.startForJoinedWallets()
            val dao = database.scopedLedgerDao()
            val entries = authority.transact(permit) { dao.getRetryable(actor.scopeKey, actor.subject.toString(), 3) }
            var pushed = 0
            var failed = 0
            for (entry in entries) {
                try {
                    if (commit.pushOne(permit, entry.operationId, 3)) pushed++
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    authority.requireCurrent(permit)
                    if (error is SharedWalletSessionRequiredException) throw error
                    com.notepay.core.common.AppLogger.w("SharedLedgerSync", "Owned push failed: ${error.javaClass.simpleName}")
                    failed++
                    // Keep unresolved row and its existing revision for exact response recovery.
                    // OwnedOutboxCommit performs exact failure CAS when a remote call fails.
                }
            }
            var pulled = 0
            for (wallet in wallets) pulled += owned.pullTransactions(client, permit, wallet)
            val (pending, retryable) = authority.transact(permit) {
                dao.countUnresolvedOwned(actor.scopeKey) to dao.getRetryable(actor.scopeKey, actor.subject.toString(), 3).size
            }
            SyncSummary(
                pushedCount = pushed, failedPushCount = failed, pulledTransactionsCount = pulled,
                pulledWalletsCount = wallets.size, pendingPushCount = pending, retryablePushCount = retryable,
            )
        }.fold(
            onSuccess = { Result.success(it) },
            onFailure = { Result.failure(normalizeSharedWalletSyncError(it)) },
        )
    }

    override suspend fun startRealtimeSync() {
        realtimeManager.startForJoinedWallets()
    }

    override suspend fun stopRealtimeSync() {
        realtimeManager.stopAll()
    }

    private suspend fun <T> executeCloudCall(block: suspend (SupabaseClient, LedgerAuthority.Permit) -> T): Result<T> =
        withContext(ioDispatcher) {
            val permit = authority.permit.value?.takeIf { it.actor != null }
                ?: return@withContext Result.failure(SharedWalletSessionRequiredException())
            try {
                Result.success(transport.call(permit) { client -> block(client, permit) })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Result.failure(error)
            }
        }

    private fun RemoteSharedWalletInviteDto.toDomain(): SharedWalletInvite = SharedWalletInvite(
        code = code,
        walletRemoteId = walletId,
        role = SharedWalletRole.fromString(role) ?: SharedWalletRole.VIEWER,
        expiresAtEpochMs = parseEpochMsOrZero(expiresAt),
        maxUses = maxUses,
        usedCount = usedCount,
        revokedAtEpochMs = revokedAt?.let(::parseEpochMsOrZero),
    )

    private fun parseEpochMsOrZero(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        return runCatching { Instant.parse(raw.trim()).toEpochMilliseconds() }.getOrDefault(0L)
    }

    private fun generateInviteCode(): String = buildString(INVITE_CODE_LENGTH) {
        repeat(INVITE_CODE_LENGTH) {
            append(INVITE_ALPHABET[random.nextInt(INVITE_ALPHABET.length)])
        }
    }

    companion object {
        private const val INVITE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        private const val INVITE_CODE_LENGTH = 8
        private const val MIN_INVITE_CODE_LENGTH = 6
        private const val MAX_INVITE_HOURS = 24 * 30
        private const val MAX_INVITE_USES = 50
        private const val MILLIS_PER_HOUR = 3_600_000L
        private val random = SecureRandom()
    }
}
