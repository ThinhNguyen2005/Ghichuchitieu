package com.notepay.data.sync

import com.notepay.data.local.LedgerAuthority
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.entity.SharedSyncCursorEntity
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import com.notepay.data.mapper.WalletMapper
import com.notepay.data.remote.supabase.dto.RemoteSharedTransactionDto
import com.notepay.data.remote.supabase.dto.RemoteSharedWalletDto
import com.notepay.data.remote.supabase.dto.RemoteSharedWalletMemberDto
import com.notepay.domain.model.Category
import com.notepay.domain.model.SharedWalletRole
import com.notepay.domain.model.SyncStatus
import com.notepay.domain.model.Wallet
import com.notepay.domain.model.WalletPurpose
import com.notepay.domain.model.WalletType
import com.notepay.domain.money.Money
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.query.Order
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Instant

/** Owned cache operations: verified membership, stable ID paging and exact local scope commits. */
@Singleton
class OwnedSharedLedger @Inject constructor(
    private val database: NotePayDatabase,
    private val authority: LedgerAuthority,
    private val walletMapper: WalletMapper,
) {
    private val dao get() = database.scopedLedgerDao()
    internal data class Membership(val remote: RemoteSharedWalletDto, val role: SharedWalletRole)

    internal suspend fun fetchMemberships(client: SupabaseClient, subject: UUID): List<Membership> {
        val result = mutableListOf<Membership>()
        var after: String? = null
        repeat(MAX_PAGES) {
            val previous = after
            val members = client.postgrest["shared_wallet_members"].select {
                filter {
                    eq("user_id", subject.toString())
                    previous?.let { gt("wallet_id", it) }
                }
                order("wallet_id", order=Order.ASCENDING)
                range(0, PAGE_SIZE - 1)
            }.decodeList<RemoteSharedWalletMemberDto>()
            for (member in members) {
                require(member.userId == subject.toString())
                check(UUID.fromString(member.walletId).toString() == member.walletId)
                check(after == null || member.walletId > checkNotNull(after))
                val role = checkNotNull(SharedWalletRole.fromString(member.role)) { "Unknown shared wallet role" }
                val remote = client.postgrest["shared_wallets"].select {
                    filter { eq("id", member.walletId) }
                }.decodeList<RemoteSharedWalletDto>().singleOrNull() ?: error("Membership wallet unavailable")
                require(remote.id == member.walletId)
                result += Membership(remote, role)
                after = member.walletId
            }
            if (members.size < PAGE_SIZE) return result
        }
        error("Membership page bound exceeded")
    }

    /**
     * Positive, complete membership snapshot only. Revoke visibility, not identity
     * or stored history; no legacy adoption based on a remote wallet ID.
     */
    internal suspend fun commitMemberships(
        permit: LedgerAuthority.Permit, memberships: List<Membership>,
    ): List<WalletEntity> = authority.transact(permit) {
        installVerifiedMemberships(checkNotNull(permit.accountScope), memberships)
    }

    internal suspend fun installVerifiedMemberships(scope: String, memberships: List<Membership>): List<WalletEntity> {
        require(scope.startsWith("ACCOUNT:"))
        val joined = memberships.map { it.remote.id }.toSet()
        require(joined.size == memberships.size)
        dao.getOwnedWallets(scope).forEach { cached ->
            val remoteId = cached.remoteId
            if (remoteId != null && remoteId !in joined) {
                dao.withholdMembership(scope, remoteId)
                database.sharedSyncCursorDao().delete(scope, remoteId)
            }
        }
        return memberships.map { upsertMembershipInTransaction(scope, it) }
    }

    internal suspend fun upsertMembershipInTransaction(scope: String, member: Membership): WalletEntity {
        val remote = member.remote
        val candidates = dao.getOwnedWalletCandidates(scope, remote.id)
        check(candidates.size <= 1) { "Ambiguous owned wallet cache" }
        val prior = candidates.singleOrNull()
        val now = System.currentTimeMillis()
        val wallet = (prior?.let(walletMapper::toDomain) ?: Wallet(
            name = remote.name.trim().take(Wallet.MAX_NAME_LENGTH),
            initialBalance = Money.ZERO, iconKey = Wallet.ICON_BANK, colorKey = Wallet.COLOR_PRIMARY,
            isActive = false, type = WalletType.BANK, purpose = WalletPurpose.SHARED,
        )).copy(
            name = remote.name.trim().take(Wallet.MAX_NAME_LENGTH),
            budgetLimit = remote.monthlyBudgetMinor?.let(::Money),
            currencyCode = remote.currency,
            remoteId = remote.id, isShared = true, purpose = WalletPurpose.SHARED,
            syncStatus = SyncStatus.SYNCED, sharedRole = member.role,
            updatedAtEpochMs = now,
        )
        val owned = walletMapper.toEntity(wallet).copy(scopeKey = scope)
        val id = if (owned.id == 0L) dao.insertWallet(owned) else {
            check(dao.updateWallet(owned) == 1)
            owned.id
        }
        return owned.copy(id = id)
    }

    internal suspend fun pullTransactions(client: SupabaseClient, permit: LedgerAuthority.Permit, wallet: WalletEntity): Int {
        val actor = checkNotNull(permit.actor)
        val remoteId = checkNotNull(wallet.remoteId)
        require(wallet.scopeKey == actor.scopeKey)
        var after: String? = null
        var total = 0
        repeat(MAX_PAGES) {
            val previous = after
            val rows = client.postgrest["shared_transactions"].select {
                filter {
                    eq("wallet_id", remoteId)
                    previous?.let { gt("id", it) }
                }
                order("id", order=Order.ASCENDING)
                range(0, PAGE_SIZE - 1)
            }.decodeList<RemoteSharedTransactionDto>()
            if (rows.isEmpty()) return total
            after = applyVerifiedPage(permit, wallet, after, rows)
            total += rows.size
            if (rows.size < PAGE_SIZE) return total
        }
        error("Transaction page bound exceeded")
    }

    /** Same transaction path used by the real pull and isolated synthetic page fixtures. */
    internal suspend fun applyVerifiedPage(
        permit: LedgerAuthority.Permit, wallet: WalletEntity, previous: String?,
        rows: List<RemoteSharedTransactionDto>,
    ): String? = authority.transact(permit) {
        val actor = checkNotNull(permit.actor)
        val current = checkNotNull(dao.getWallet(actor.scopeKey, wallet.id))
        val remoteId = checkNotNull(wallet.remoteId)
        require(current.scopeKey == actor.scopeKey && current.remoteId == remoteId)
        var after = previous
        for (remote in rows) {
            val id = checkNotNull(remote.id)
            require(UUID.fromString(id).toString() == id && (after == null || id > checkNotNull(after)))
            require(remote.walletId == remoteId)
            applyRemote(actor.scopeKey, current.id, remote, id)
            after = id
        }
        if (rows.isNotEmpty()) {
            val last = rows.last()
            database.sharedSyncCursorDao().upsert(SharedSyncCursorEntity(
                actor.scopeKey, remoteId, parseTime(checkNotNull(last.updatedAt)), checkNotNull(last.id),
            ))
        }
        after
    }

    private suspend fun applyRemote(scope: String, walletId: Long, remote: RemoteSharedTransactionDto, remoteId: String) {
        val byRemote = dao.getOwnedRemoteTransaction(scope, remoteId)
        val byOp = dao.getOwnedOperation(scope, remote.operationId)
        require(byRemote == null || byOp == null || byRemote.id == byOp.id)
        val previous = byRemote ?: byOp
        require(previous == null || previous.walletId == walletId &&
            (previous.operationId == null || previous.operationId == remote.operationId))
        require(UUID.fromString(remote.operationId).toString() == remote.operationId && remote.amountMinor > 0)
        require(remote.type in setOf("INCOME", "EXPENSE"))
        val updatedAt = parseTime(checkNotNull(remote.updatedAt))
        val occurredAt = parseTime(remote.occurredAt)
        val deletedAt = remote.deletedAt?.let(::parseTime)
        val author = UUID.fromString(checkNotNull(remote.createdBy)).toString()
        // Outstanding owned local changes remain queued; never let a pull retire the outbox.
        if (previous?.syncStatus in setOf("PENDING", "FAILED")) return
        if (previous != null && shouldKeepPrevious(previous, updatedAt, deletedAt)) return
        val row = TransactionEntity(
            id = previous?.id ?: 0L,
            amountCents = remote.amountMinor, type = remote.type, category = Category.safeValueOf(remote.categoryId).id,
            note = remote.note, occurredAt = occurredAt, walletId = walletId,
            createdAt = previous?.createdAt ?: occurredAt, isAutoCapture = previous?.isAutoCapture ?: false,
            isInternalTransfer = previous?.isInternalTransfer ?: false,
            transferGroupId = previous?.transferGroupId, remoteId = remoteId, operationId = remote.operationId,
            syncStatus = "SYNCED", createdByUserId = author, createdByName = remote.createdByName.ifBlank { null },
            updatedAtEpochMs = updatedAt, deletedAtEpochMs = deletedAt, scopeKey = scope,
        )
        if (row.id == 0L) dao.insertTransaction(row) else check(dao.updateTransaction(row) == 1)
    }

    private fun shouldKeepPrevious(previous: TransactionEntity, updatedAt: Long, deletedAt: Long?): Boolean {
        val wouldResurrectTombstone = previous.updatedAtEpochMs == updatedAt &&
            previous.deletedAtEpochMs != null && deletedAt == null
        return previous.updatedAtEpochMs > updatedAt || wouldResurrectTombstone
    }

    private fun parseTime(raw: String): Long = Instant.parse(raw).toEpochMilliseconds().also { require(it > 0L) }

    companion object {
        private const val PAGE_SIZE = 200L
        private const val MAX_PAGES = 200
    }
}
