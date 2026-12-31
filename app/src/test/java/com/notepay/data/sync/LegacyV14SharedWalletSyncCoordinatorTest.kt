package com.notepay.data.sync

import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import com.notepay.data.mapper.TransactionMapper
import com.notepay.data.remote.supabase.SharedTransactionRemoteGateway
import com.notepay.data.remote.supabase.SupabaseClientProvider
import com.notepay.data.remote.supabase.dto.OutboxTransactionPayload
import com.notepay.data.remote.supabase.dto.RemoteSharedTransactionDto
import com.notepay.domain.model.AuthUser
import com.notepay.domain.model.SharedWalletRole
import com.notepay.domain.model.SyncStatus
import com.notepay.domain.model.Wallet
import com.notepay.domain.money.Money
import com.notepay.domain.repository.AuthRepository
import com.notepay.domain.shared.SharedWalletPermissionDeniedException
import io.github.jan.supabase.SupabaseClient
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
import kotlin.test.assertFailsWith

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class LegacyV14SharedWalletCoordinatorTest {

    private lateinit var database: NotePayDatabase
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }
    private var currentUser: AuthUser? = AuthUser(uid = "uid-owner", displayName = "Owner")
    private var fixedTimeMs = 1_760_000_000_000L

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            NotePayDatabase::class.java,
        )
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        database.close()
    }

    private fun newCoordinator(): LegacyV14SharedWalletCoordinator {
        val outboxProcessor = SyncOutboxProcessor(
            outboxDao = database.syncOutboxDao(),
            transactionDao = database.transactionDao(),
            remoteGateway = OfflineRemoteGateway,
            json = json,
            nowEpochMs = { fixedTimeMs },
            database = database,
        )
        val authRepo = object : AuthRepository {
            override fun observeAuthState(): Flow<AuthUser?> = flowOf(currentUser)
            override val currentUser: AuthUser? get() = this@LegacyV14SharedWalletCoordinatorTest.currentUser
            override suspend fun signInWithGoogle(idToken: String, rawNonce: String?): Result<AuthUser> =
                Result.failure(UnsupportedOperationException())
            override suspend fun signOut(): Result<Unit> = Result.success(Unit)
        }
        val supabaseProvider = object : SupabaseClientProvider(json) {
            override val isConfigured: Boolean = false
            override val client: SupabaseClient? = null
        }
        return LegacyV14SharedWalletCoordinator(
            context = RuntimeEnvironment.getApplication(),
            outboxProcessor = outboxProcessor,
            transactionDao = database.transactionDao(),
            transactionMapper = TransactionMapper(),
            authRepository = authRepo,
            supabaseClientProvider = supabaseProvider,
            database = database,
        )
    }

    private suspend fun seedWallet(
        isShared: Boolean = true,
        remoteId: String? = "remote-wallet-1",
        role: SharedWalletRole? = SharedWalletRole.OWNER,
    ): Wallet {
        val walletId = database.walletDao().upsert(
            WalletEntity(
                name = if (isShared) "Shared Wallet" else "Personal Wallet",
                initialBalanceCents = 0L,
                iconKey = "bank",
                colorKey = "primary",
                createdAt = 1_000L,
                purpose = if (isShared) "SHARED" else "PERSONAL",
                remoteId = remoteId,
                isShared = isShared,
                sharedRole = role?.name,
                syncStatus = if (isShared) SyncStatus.SYNCED.name else SyncStatus.LOCAL_ONLY.name,
            ),
        )
        return Wallet(
            id = walletId,
            name = if (isShared) "Shared Wallet" else "Personal Wallet",
            initialBalance = Money(0L),
            iconKey = "bank",
            colorKey = "primary",
            remoteId = remoteId,
            isShared = isShared,
            sharedRole = role,
            syncStatus = if (isShared) SyncStatus.SYNCED else SyncStatus.LOCAL_ONLY,
        )
    }

    @Test
    fun `deleteSharedTransaction rejects reconciled income without tombstone or outbox`() = runTest {
        val wallet = seedWallet()
        val tx = TransactionEntity(
            amountCents = 50_000_00L, type = "INCOME", category = "OTHER", note = "Reconciliation",
            occurredAt = 5_000L, walletId = wallet.id, createdAt = 5_000L, createdByUserId = "uid-owner",
        )
        val incomeId = database.transactionDao().upsert(tx)
        val expenseId = database.transactionDao().upsert(tx.copy(type = "EXPENSE", category = "FOOD"))
        database.billSplitDao().upsert(com.notepay.data.local.entity.BillSplitEntity(
            transactionId = expenseId, debtorName = "An", amountCents = tx.amountCents,
            isPaid = true, memoCode = "TEST", paidAt = 6_000L, createdAt = 1_000L,
            reconciliationTxId = incomeId,
        ))
        assertFailsWith<com.notepay.domain.model.ReconciledTransactionException> {
            newCoordinator().deleteSharedTransaction(wallet, incomeId, nowEpochMs = 10_000L)
        }
        assertThat(database.transactionDao().getById(incomeId)?.deletedAtEpochMs).isNull()
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
        assertThat(database.billSplitDao().countByReconciliationTxId(incomeId)).isEqualTo(1)
    }

    @Test
    fun `deleteSharedTransaction writes generated operationId to both transactions and sync_outbox`() = runTest {
        val wallet = seedWallet()
        val txId = database.transactionDao().upsert(
            TransactionEntity(
                amountCents = 50_000_00L,
                type = "EXPENSE",
                category = "FOOD",
                note = "Legacy shared tx without opId",
                occurredAt = 5_000L,
                walletId = wallet.id,
                createdAt = 5_000L,
                operationId = null,
                syncStatus = SyncStatus.SYNCED.name,
                createdByUserId = "uid-owner",
                updatedAtEpochMs = 5_000L,
            ),
        )
        val coordinator = newCoordinator()

        val deleted = coordinator.deleteSharedTransaction(wallet, txId, nowEpochMs = 10_000L)

        assertThat(deleted).isTrue()
        val savedTx = database.transactionDao().getById(txId)!!
        val outboxItems = database.syncOutboxDao().getAll()
        assertThat(savedTx.operationId).isNotNull()
        assertThat(savedTx.operationId).isNotEmpty()
        assertThat(savedTx.deletedAtEpochMs).isEqualTo(10_000L)
        assertThat(savedTx.updatedAtEpochMs).isEqualTo(10_000L)
        assertThat(savedTx.syncStatus).isEqualTo(SyncStatus.PENDING.name)
        assertThat(outboxItems).hasSize(1)
        assertThat(outboxItems.single().operationId).isEqualTo(savedTx.operationId)

        val payload = json.decodeFromString(
            OutboxTransactionPayload.serializer(),
            outboxItems.single().payloadJson,
        )
        assertThat(payload.operationId).isEqualTo(savedTx.operationId)
        assertThat(payload.deletedAtEpochMs).isEqualTo(10_000L)
        assertThat(payload.updatedAtEpochMs).isEqualTo(10_000L)
    }

    @Test
    fun `deleteSharedTransaction advances updatedAtEpochMs monotonically even when nowEpochMs is older`() = runTest {
        val wallet = seedWallet()
        val txId = database.transactionDao().upsert(
            TransactionEntity(
                amountCents = 80_000_00L,
                type = "EXPENSE",
                category = "TRANSPORT",
                note = "Monotonic LWW delete",
                occurredAt = 10_000L,
                walletId = wallet.id,
                createdAt = 10_000L,
                operationId = "existing-op-1",
                syncStatus = SyncStatus.SYNCED.name,
                createdByUserId = "uid-owner",
                updatedAtEpochMs = 20_000L,
            ),
        )
        val coordinator = newCoordinator()

        val deleted = coordinator.deleteSharedTransaction(wallet, txId, nowEpochMs = 15_000L)

        assertThat(deleted).isTrue()
        val savedTx = database.transactionDao().getById(txId)!!
        assertThat(savedTx.operationId).isEqualTo("existing-op-1")
        assertThat(savedTx.deletedAtEpochMs).isEqualTo(15_000L)
        assertThat(savedTx.updatedAtEpochMs).isEqualTo(20_001L)

        val outbox = database.syncOutboxDao().getByOperationId("existing-op-1")!!
        val payload = json.decodeFromString(OutboxTransactionPayload.serializer(), outbox.payloadJson)
        assertThat(payload.updatedAtEpochMs).isEqualTo(20_001L)
        assertThat(payload.deletedAtEpochMs).isEqualTo(15_000L)
    }

    @Test
    fun `deleteSharedTransaction rejects viewer role without modifying transaction or outbox`() = runTest {
        val viewerWallet = seedWallet(role = SharedWalletRole.VIEWER)
        currentUser = AuthUser(uid = "uid-viewer", displayName = "Viewer")
        val txId = database.transactionDao().upsert(
            TransactionEntity(
                amountCents = 30_000_00L,
                type = "EXPENSE",
                category = "FOOD",
                note = "Owner tx",
                occurredAt = 5_000L,
                walletId = viewerWallet.id,
                createdAt = 5_000L,
                operationId = "op-viewer-test",
                syncStatus = SyncStatus.SYNCED.name,
                createdByUserId = "uid-owner",
                updatedAtEpochMs = 5_000L,
            ),
        )
        val coordinator = newCoordinator()

        assertFailsWith<SharedWalletPermissionDeniedException> {
            coordinator.deleteSharedTransaction(viewerWallet, txId, nowEpochMs = 10_000L)
        }

        val untouched = database.transactionDao().getById(txId)!!
        assertThat(untouched.deletedAtEpochMs).isNull()
        assertThat(untouched.syncStatus).isEqualTo(SyncStatus.SYNCED.name)
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
    }

    @Test
    fun `deleteSharedTransactionInTransaction returns false for personal wallet`() = runTest {
        val personalWallet = seedWallet(isShared = false, remoteId = null, role = null)
        val txId = database.transactionDao().upsert(
            TransactionEntity(
                amountCents = 25_000_00L,
                type = "EXPENSE",
                category = "FOOD",
                note = "Personal tx",
                occurredAt = 5_000L,
                walletId = personalWallet.id,
                createdAt = 5_000L,
            ),
        )
        val coordinator = newCoordinator()

        val result = coordinator.deleteSharedTransactionInTransaction(personalWallet, txId, nowEpochMs = 10_000L)

        assertThat(result).isFalse()
        assertThat(database.transactionDao().getById(txId)?.deletedAtEpochMs).isNull()
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
    }

    private object OfflineRemoteGateway : SharedTransactionRemoteGateway {
        override val isAvailable: Boolean = false
        override suspend fun upsertTransaction(payload: RemoteSharedTransactionDto): RemoteSharedTransactionDto =
            throw UnsupportedOperationException()
        override suspend fun fetchTransactions(walletRemoteId: String): List<RemoteSharedTransactionDto> = emptyList()
    }
}
