package com.notepay.data.repository

import android.content.Context
import androidx.core.content.edit
import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.entity.DebtEntity
import com.notepay.data.local.entity.DebtPaymentEntity
import com.notepay.data.local.entity.SyncOutboxEntity
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import com.notepay.data.mapper.WalletMapper
import com.notepay.data.remote.supabase.SharedTransactionRemoteGateway
import com.notepay.data.remote.supabase.SupabaseClientProvider
import com.notepay.data.remote.supabase.dto.RemoteSharedTransactionDto
import com.notepay.data.remote.supabase.dto.RemoteSharedWalletDto
import com.notepay.data.remote.supabase.dto.RemoteSharedWalletMemberDto
import com.notepay.data.sync.SharedWalletRealtimeManager
import com.notepay.data.sync.SyncOutboxProcessor
import com.notepay.domain.model.AuthUser
import com.notepay.domain.model.SharedWalletRole
import com.notepay.domain.model.SyncStatus
import com.notepay.domain.repository.AuthRepository
import com.notepay.domain.repository.SharedWalletCurrencyConflictException
import com.notepay.domain.repository.SharedWalletLedgerConflictException
import com.notepay.domain.shared.SharedWalletPermissionGuard
import io.github.jan.supabase.SupabaseClient
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import kotlin.test.assertFailsWith
import kotlin.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class SharedWalletSyncCursorTest {

    private lateinit var context: Context
    private lateinit var database: NotePayDatabase
    private lateinit var realtimeManager: SharedWalletRealtimeManager
    private lateinit var cursorStore: SharedPrefsSyncCursorStore
    private val walletMapper = WalletMapper()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(SharedPrefsSyncCursorStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit { clear() }
        database = Room.inMemoryDatabaseBuilder(context, NotePayDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        realtimeManager = mockk(relaxed = true)
        cursorStore = SharedPrefsSyncCursorStore(context)
    }

    @After
    fun tearDown() {
        database.close()
        context.getSharedPreferences(SharedPrefsSyncCursorStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit { clear() }
    }

    @Test
    fun `pullWalletTransactions paginates and advances cursor only after commit`() = runTest {
        val walletId = insertSharedWallet(remoteId = "remote-w1", role = SharedWalletRole.EDITOR)
        val wallet = walletMapper.toDomain(requireNotNull(database.walletDao().getById(walletId)))
        val gateway = FakePaginatedGateway(
            allRows = listOf(
                remoteTx("tx-1", "remote-w1", "2026-09-15T10:00:01Z"),
                remoteTx("tx-2", "remote-w1", "2026-09-15T10:00:02Z"),
                remoteTx("tx-3", "remote-w1", "2026-09-15T10:00:03Z"),
                remoteTx("tx-4", "remote-w1", "2026-09-15T10:00:04Z"),
                remoteTx("tx-5", "remote-w1", "2026-09-15T10:00:05Z"),
            ),
        )
        val repository = newRepository(gateway = gateway, pageSize = 2L)

        val firstPullCount = repository.pullWalletTransactions(wallet)

        assertThat(firstPullCount).isEqualTo(5)
        assertThat(gateway.requests).containsExactly(
            FetchRequest("remote-w1", null, 0L, 2L),
            FetchRequest("remote-w1", null, 2L, 2L),
            FetchRequest("remote-w1", null, 4L, 2L),
        ).inOrder()
        assertThat(database.transactionDao().getAll()).hasSize(5)
        assertThat(cursorStore.getCursorEpochMs("remote-w1"))
            .isEqualTo(Instant.parse("2026-09-15T10:00:05Z").toEpochMilliseconds())

        gateway.requests.clear()
        gateway.allRows += remoteTx("tx-6", "remote-w1", "2026-09-15T10:05:00Z")

        val secondPullCount = repository.pullWalletTransactions(wallet)

        assertThat(secondPullCount).isEqualTo(1)
        assertThat(gateway.requests).containsExactly(
            FetchRequest("remote-w1", "2026-09-15T10:00:05Z", 0L, 2L),
        )
        assertThat(database.transactionDao().getAll()).hasSize(6)
        assertThat(cursorStore.getCursorEpochMs("remote-w1"))
            .isEqualTo(Instant.parse("2026-09-15T10:05:00Z").toEpochMilliseconds())
    }

    @Test
    fun `pullWalletTransactions leaves cursor unchanged when later page fails`() = runTest {
        val walletId = insertSharedWallet(remoteId = "remote-w1", role = SharedWalletRole.EDITOR)
        val wallet = walletMapper.toDomain(requireNotNull(database.walletDao().getById(walletId)))
        val gateway = FakePaginatedGateway(
            allRows = listOf(
                remoteTx("tx-1", "remote-w1", "2026-09-15T10:00:01Z"),
                remoteTx("tx-2", "remote-w1", "2026-09-15T10:00:02Z"),
                remoteTx("tx-3", "remote-w1", "2026-09-15T10:00:03Z"),
            ),
            failOnOffset = 2L,
        )
        val repository = newRepository(gateway = gateway, pageSize = 2L)

        assertFailsWith<IOException> {
            repository.pullWalletTransactions(wallet)
        }

        assertThat(cursorStore.getCursorEpochMs("remote-w1")).isNull()
    }

    @Test
    fun `cleanupRemovedSharedWallets demotes kicked wallet stops realtime and clears cursor`() = runTest {
        val keptId = insertSharedWallet(remoteId = "remote-keep", role = SharedWalletRole.OWNER)
        val kickedId = insertSharedWallet(remoteId = "remote-kicked", role = SharedWalletRole.VIEWER)
        cursorStore.setCursorEpochMs("remote-keep", 1_760_000_001_000L)
        cursorStore.setCursorEpochMs("remote-kicked", 1_760_000_002_000L)
        val repository = newRepository(gateway = FakePaginatedGateway())

        val demotedCount = repository.cleanupRemovedSharedWallets(joinedRemoteIds = setOf("remote-keep"))

        assertThat(demotedCount).isEqualTo(1)
        val kickedWallet = requireNotNull(database.walletDao().getById(kickedId))
        assertThat(kickedWallet.isShared).isFalse()
        assertThat(kickedWallet.sharedRole).isNull()
        assertThat(kickedWallet.syncStatus).isEqualTo(SyncStatus.LOCAL_ONLY.name)

        val keptWallet = requireNotNull(database.walletDao().getById(keptId))
        assertThat(keptWallet.isShared).isTrue()
        assertThat(keptWallet.sharedRole).isEqualTo(SharedWalletRole.OWNER.name)
        assertThat(keptWallet.syncStatus).isEqualTo(SyncStatus.SYNCED.name)

        coVerify(exactly = 1) { realtimeManager.stopForWallet("remote-kicked") }
        coVerify(exactly = 0) { realtimeManager.stopForWallet("remote-keep") }
        assertThat(cursorStore.getCursorEpochMs("remote-kicked")).isNull()
        assertThat(cursorStore.getCursorEpochMs("remote-keep")).isEqualTo(1_760_000_001_000L)
    }

    @Test
    fun `cleanupRemovedSharedWallets demotes all shared wallets when remote memberships empty`() = runTest {
        val lastWalletId = insertSharedWallet(remoteId = "remote-last", role = SharedWalletRole.EDITOR)
        cursorStore.setCursorEpochMs("remote-last", 1_760_000_003_000L)
        val repository = newRepository(gateway = FakePaginatedGateway())

        val demotedCount = repository.cleanupRemovedSharedWallets(joinedRemoteIds = emptySet())

        assertThat(demotedCount).isEqualTo(1)
        val demoted = requireNotNull(database.walletDao().getById(lastWalletId))
        assertThat(demoted.isShared).isFalse()
        assertThat(demoted.sharedRole).isNull()
        assertThat(demoted.syncStatus).isEqualTo(SyncStatus.LOCAL_ONLY.name)
        coVerify(exactly = 1) { realtimeManager.stopForWallet("remote-last") }
        assertThat(cursorStore.getCursorEpochMs("remote-last")).isNull()
    }

    @Test
    fun repaymentConflictRollsBackThePageWithoutAdvancingCursorOrSkippingOtherWallets() = runTest {
        val walletA = insertSharedWallet("remote-a", SharedWalletRole.OWNER)
        val walletB = insertSharedWallet("remote-b", SharedWalletRole.OWNER)
        val existingTime = Instant.parse("2026-09-15T10:00:00Z").toEpochMilliseconds()
        val linked = TransactionEntity(
            amountCents = 500L, type = "INCOME", category = "INCOME_OTHER", note = "Synthetic repayment",
            occurredAt = existingTime, walletId = walletA, createdAt = existingTime, remoteId = "tx-payment",
            operationId = "op-tx-payment", syncStatus = SyncStatus.SYNCED.name, updatedAtEpochMs = existingTime,
        )
        val linkedId = database.transactionDao().upsert(linked)
        val debtId = database.debtDao().insertDebt(
            DebtEntity(personName = "Synthetic", type = "LEND", originalAmountCents = 5_000L, walletId = walletA, createdAt = existingTime),
        )
        database.debtDao().insertPayment(
            DebtPaymentEntity(debtId = debtId, amountCents = 500L, walletId = walletA, paidAt = existingTime, transactionId = linkedId),
        )
        val conflicting = remoteTx("tx-payment", "remote-a", "2026-09-15T10:00:02Z").copy(
            type = "INCOME", amountMinor = 600L, occurredAt = "2026-09-15T10:00:00Z",
        )
        val gateway = FakePaginatedGateway(listOf(
            remoteTx("ordinary-a", "remote-a", "2026-09-15T10:00:01Z"), conflicting,
            remoteTx("ordinary-b", "remote-b", "2026-09-15T10:00:03Z"),
        ))
        val walletIds = listOf("remote-a", "remote-b")
        val memberships = walletIds.map { RemoteSharedWalletMemberDto(it, "uid-1", role = "OWNER") }
        val metadata = walletIds.map { RemoteSharedWalletDto(it, "Synthetic $it") }
        cursorStore.setCursorEpochMs("remote-a", existingTime)

        val repository = newRepository(gateway)
        assertFailsWith<SharedWalletLedgerConflictException> { repository.syncVerifiedWallets(memberships, metadata) }
        assertThat(database.transactionDao().getById(linkedId)).isEqualTo(linked.copy(id = linkedId))
        assertThat(database.transactionDao().getByRemoteId("ordinary-a")).isNull()
        assertThat(cursorStore.getCursorEpochMs("remote-a")).isEqualTo(existingTime)
        assertThat(database.transactionDao().getByRemoteId("ordinary-b")?.walletId).isEqualTo(walletB)
        assertThat(cursorStore.getCursorEpochMs("remote-b")).isNotNull()

        // A subsequent sync cannot read a hard-deleted row back through the gateway.
        cursorStore.rememberHardDeleteConflict("remote-a", "tx-payment")
        gateway.allRows.remove(conflicting)
        gateway.requests.clear()
        assertFailsWith<SharedWalletLedgerConflictException> {
            newRepository(gateway).syncVerifiedWallets(memberships, metadata)
        }
        assertThat(gateway.requests.map { it.walletRemoteId }).containsExactly("remote-b")
        assertThat(SharedPrefsSyncCursorStore(context).hardDeleteConflicts("remote-a")).containsExactly("tx-payment")
        assertThat(database.transactionDao().getById(linkedId)).isEqualTo(linked.copy(id = linkedId))
        assertThat(cursorStore.getCursorEpochMs("remote-a")).isEqualTo(existingTime)
    }

    @Test
    fun `currency conflict pauses only that wallet and preserves its unmodified outbox`() = runTest {
        val first = insertSharedWallet("remote-a", SharedWalletRole.OWNER)
        val second = insertSharedWallet("remote-b", SharedWalletRole.OWNER)
        database.debtDao().insertDebt(
            DebtEntity(personName = "Synthetic", type = "LEND", originalAmountCents = 5000L, walletId = first, createdAt = 1L),
        )
        val gateway = FakePaginatedGateway(
            allRows = listOf(
                remoteTx("tx-a", "remote-a", "2026-09-15T10:00:01Z"),
                remoteTx("tx-b", "remote-b", "2026-09-15T10:00:02Z"),
            ),
        )
        val processor = newOutboxProcessor(gateway)
        for ((walletId, remoteId) in listOf(first to "remote-a", second to "remote-b")) {
            val row = TransactionEntity(
                amountCents = 100L, type = "EXPENSE", category = "FOOD", note = "Synthetic",
                occurredAt = 5L, walletId = walletId, createdAt = 5L, operationId = "queued-$remoteId",
                updatedAtEpochMs = 5L, syncStatus = SyncStatus.PENDING.name,
            )
            val transactionId = database.transactionDao().upsert(row)
            processor.enqueueTransactionUpsert(remoteId, row.copy(id = transactionId))
        }
        val initialQueue = requireNotNull(database.syncOutboxDao().getByOperationId("queued-remote-a")).copy(
            status = SyncOutboxEntity.STATUS_FAILED,
            retryCount = 2,
            lastError = SyncOutboxEntity.ERROR_PUSH_FAILED,
        )
        database.syncOutboxDao().upsert(initialQueue)
        val mismatchedQueue = initialQueue.copy(operationId = "mismatched-wallets", walletRemoteId = "remote-b")
        database.syncOutboxDao().upsert(mismatchedQueue)
        val repository = newRepository(gateway)
        val memberships = listOf(
            RemoteSharedWalletMemberDto("remote-a", "uid-1", role = "VIEWER"),
            RemoteSharedWalletMemberDto("remote-b", "uid-1", role = "EDITOR"),
        )
        val metadata = listOf(
            RemoteSharedWalletDto("remote-a", "A", currency = "USD"),
            RemoteSharedWalletDto("remote-b", "B", currency = "VND"),
        )

        assertFailsWith<SharedWalletCurrencyConflictException> { repository.syncVerifiedWallets(memberships, metadata) }

        assertThat(gateway.pushed.map { it.operationId }).containsExactly("queued-remote-b")
        assertThat(gateway.requests.map { it.walletRemoteId }).containsExactly("remote-b")
        assertThat(database.syncOutboxDao().getAll()).containsExactly(initialQueue, mismatchedQueue)
        assertThat(database.transactionDao().getByRemoteId("tx-a")).isNull()
        assertThat(database.transactionDao().getByRemoteId("tx-b")?.walletId).isEqualTo(second)
        assertThat(cursorStore.getCursorEpochMs("remote-a")).isNull()
        val paused = walletMapper.toDomain(requireNotNull(database.walletDao().getById(first)))
        assertThat(paused.isShared).isTrue()
        assertThat(paused.sharedRole).isEqualTo(SharedWalletRole.VIEWER)
        assertThat(paused.syncStatus).isEqualTo(SyncStatus.FAILED)
        assertThat(paused.currencyCode).isEqualTo("VND")
        assertThat(SharedWalletPermissionGuard.canAddTransaction(paused.copy(sharedRole = SharedWalletRole.OWNER)))
            .isFalse()
        coVerify(exactly = 1) { realtimeManager.stopForWallet("remote-a") }
        coVerify(exactly = 0) { realtimeManager.stopForWallet("remote-b") }

        val matchingMetadata = listOf(metadata.first().copy(currency = "VND"), metadata.last())
        val readOnlySummary = repository.syncVerifiedWallets(memberships, matchingMetadata)
        assertThat(readOnlySummary.pushedCount).isEqualTo(0)
        assertThat(database.syncOutboxDao().getAll()).containsExactly(initialQueue, mismatchedQueue)
        assertThat(database.transactionDao().getByRemoteId("tx-a")?.walletId).isEqualTo(first)
        assertThat(database.walletDao().getById(first)?.syncStatus).isEqualTo(SyncStatus.SYNCED.name)

        val recovered = repository.syncVerifiedWallets(
            listOf(memberships.first().copy(role = "EDITOR"), memberships.last()), matchingMetadata,
        )
        assertThat(recovered.pushedCount).isEqualTo(1)
        assertThat(gateway.pushed.map { it.operationId }).containsExactly("queued-remote-b", "queued-remote-a").inOrder()
        assertThat(database.syncOutboxDao().getAll()).containsExactly(mismatchedQueue)
    }

    private suspend fun insertSharedWallet(remoteId: String, role: SharedWalletRole): Long =
        database.walletDao().upsert(
            WalletEntity(
                name = "Shared $remoteId",
                initialBalanceCents = 0L,
                iconKey = "bank",
                colorKey = "primary",
                isActive = false,
                createdAt = 1_760_000_000_000L,
                remoteId = remoteId,
                isShared = true,
                syncStatus = SyncStatus.SYNCED.name,
                sharedRole = role.name,
                updatedAtEpochMs = 1_760_000_000_000L,
            ),
        )

    private fun newRepository(
        gateway: SharedTransactionRemoteGateway,
        pageSize: Long = SharedTransactionRemoteGateway.DEFAULT_PAGE_SIZE,
    ): SharedWalletRepositoryImpl {
        val clientProvider = object : SupabaseClientProvider(json) {
            override val isConfigured: Boolean = false
            override val client: SupabaseClient? = null
        }
        val authRepo = object : AuthRepository {
            override fun observeAuthState(): Flow<AuthUser?> = flowOf(null)
            override val currentUser: AuthUser? = null
            override suspend fun signInWithGoogle(idToken: String, rawNonce: String?): Result<AuthUser> =
                Result.failure(UnsupportedOperationException())
            override suspend fun signOut(): Result<Unit> = Result.success(Unit)
        }
        return SharedWalletRepositoryImpl(
            clientProvider = clientProvider,
            remoteGateway = gateway,
            outboxProcessor = newOutboxProcessor(gateway),
            realtimeManager = realtimeManager,
            walletDao = database.walletDao(),
            syncOutboxDao = database.syncOutboxDao(),
            walletMapper = walletMapper,
            authRepository = authRepo,
            database = database,
            cursorStore = cursorStore,
            ioDispatcher = Dispatchers.Unconfined,
            pageSize = pageSize,
        )
    }

    private fun newOutboxProcessor(gateway: SharedTransactionRemoteGateway) = SyncOutboxProcessor(
        outboxDao = database.syncOutboxDao(),
        transactionDao = database.transactionDao(),
        remoteGateway = gateway,
        json = json,
        nowEpochMs = { 1_760_000_000_000L },
        database = database,
    )

    private fun remoteTx(
        id: String,
        walletRemoteId: String,
        updatedAtIso: String,
    ): RemoteSharedTransactionDto = RemoteSharedTransactionDto(
        id = id,
        operationId = "op-$id",
        walletId = walletRemoteId,
        createdBy = "uid-1",
        createdByName = "Alice",
        type = "EXPENSE",
        amountMinor = 50_000_00L,
        categoryId = "FOOD",
        note = "Lunch $id",
        occurredAt = updatedAtIso,
        updatedAt = updatedAtIso,
        deletedAt = null,
    )

    private data class FetchRequest(
        val walletRemoteId: String,
        val updatedAfterIso: String?,
        val offset: Long,
        val limit: Long,
    )

    private class FakePaginatedGateway(
        allRows: List<RemoteSharedTransactionDto> = emptyList(),
        private val failOnOffset: Long? = null,
    ) : SharedTransactionRemoteGateway {
        val allRows = allRows.toMutableList()
        val requests = mutableListOf<FetchRequest>()
        val pushed = mutableListOf<RemoteSharedTransactionDto>()

        override val isAvailable: Boolean = true

        override suspend fun upsertTransaction(payload: RemoteSharedTransactionDto): RemoteSharedTransactionDto =
            payload.also { pushed += it }.copy(id = "remote-${payload.operationId}")

        override suspend fun fetchTransactions(walletRemoteId: String): List<RemoteSharedTransactionDto> =
            fetchTransactions(
                walletRemoteId = walletRemoteId,
                updatedAfterIso = null,
                offset = 0L,
                limit = SharedTransactionRemoteGateway.DEFAULT_PAGE_SIZE,
            )

        override suspend fun fetchTransactions(
            walletRemoteId: String,
            updatedAfterIso: String?,
            offset: Long,
            limit: Long,
        ): List<RemoteSharedTransactionDto> {
            requests += FetchRequest(walletRemoteId, updatedAfterIso, offset, limit)
            if (failOnOffset != null && offset == failOnOffset) {
                throw IOException("Simulated network drop at offset=$offset")
            }
            val afterMs = updatedAfterIso?.let { Instant.parse(it).toEpochMilliseconds() }
            val filtered = allRows
                .filter { row ->
                    row.walletId == walletRemoteId &&
                        (afterMs == null || Instant.parse(requireNotNull(row.updatedAt)).toEpochMilliseconds() > afterMs)
                }
                .sortedBy { Instant.parse(requireNotNull(it.updatedAt)).toEpochMilliseconds() }
            val start = offset.toInt().coerceAtLeast(0)
            if (start >= filtered.size) return emptyList()
            val endExclusive = (start + limit.toInt()).coerceAtMost(filtered.size)
            return filtered.subList(start, endExclusive)
        }
    }
}
