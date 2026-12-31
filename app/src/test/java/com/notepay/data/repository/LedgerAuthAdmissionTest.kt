package com.notepay.data.repository

import androidx.room.Room
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.gms.tasks.Tasks
import com.google.firebase.auth.AuthResult
import com.google.firebase.auth.FirebaseAuth
import com.notepay.data.local.LedgerAuthority
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.entity.SyncOutboxEntity
import com.notepay.data.mapper.TransactionMapper
import com.notepay.data.mapper.WalletMapper
import com.notepay.data.remote.supabase.LedgerAuthCoordinator
import com.notepay.data.sync.OwnedOutboxQueue
import com.notepay.data.sync.SharedWalletSyncCoordinator
import com.notepay.domain.model.Category
import com.notepay.domain.model.SharedWalletRole
import com.notepay.domain.model.SyncStatus
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.model.Wallet
import com.notepay.domain.money.Money
import io.mockk.every
import io.mockk.mockk
import java.util.UUID
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Actual repository + Room gate; only Firebase task transport is controlled.
 * No provider, real credentials, account data or production database. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LedgerAuthAdmissionTest {
    private lateinit var database: NotePayDatabase
    private lateinit var authority: LedgerAuthority
    private lateinit var coordinator: LedgerAuthCoordinator
    private lateinit var firebase: FirebaseAuth
    private lateinit var repository: AuthRepositoryImpl
    private val a = UUID.fromString("11111111-1111-4111-8111-111111111111")
    private val b = UUID.fromString("22222222-2222-4222-8222-222222222222")

    @Before
    fun setUp() = runBlocking {
        database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), NotePayDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(NotePayDatabase.LEDGER_CONTROL_CREATE_CALLBACK)
            .build()
        authority = LedgerAuthority(database, Dispatchers.IO)
        authority.open(authority.beginBoundary())
        coordinator = LedgerAuthCoordinator(authority, mockk(), mockk(), mockk(), mockk())
        firebase = mockk()
        every { firebase.currentUser } returns null
        repository = AuthRepositoryImpl({ firebase }, Dispatchers.IO, ledgerAuth = coordinator)
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun failedCredentialWithNoStatusCallbackRestoresLocalAndKeepsOriginalError() = runBlocking {
        val failure = IllegalStateException("synthetic credential failure")
        every { firebase.signInWithCredential(any()) } returns Tasks.forException<AuthResult>(failure)
        val before = checkNotNull(authority.permit.value)
        val result = repository.signInWithGoogle("synthetic-id-token")
        assertSame(failure, result.exceptionOrNull())
        val after = checkNotNull(authority.permit.value)
        assertNull(after.accountScope)
        assertEquals(before.epoch, after.epoch)
        authority.transact(after) { assertEquals("IDLE", database.ledgerControlDao().read()?.phase) }
    }

    @Test
    fun cancelledCredentialWithNoStatusCallbackRestoresLocalAndRemainsCancelled() = runBlocking {
        withTimeout(15_000L) {
            val entered = CompletableDeferred<Unit>()
            val task = TaskCompletionSource<AuthResult>()
            every { firebase.signInWithCredential(any()) } answers {
                entered.complete(Unit)
                task.task
            }
            val signIn = launch { repository.signInWithGoogle("synthetic-id-token") }
            entered.await()
            assertNull(authority.permit.value)
            signIn.cancelAndJoin()
            assertTrue(signIn.isCancelled)
            val reopened = checkNotNull(authority.permit.value)
            assertNull(reopened.accountScope)
            assertEquals("IDLE", database.ledgerControlDao().read()?.phase)
        }
    }

    @Test
    fun staleCredentialFailureCannotReopenOverNewActor() = runBlocking {
        withTimeout(15_000L) {
            val entered = CompletableDeferred<Unit>()
            val task = TaskCompletionSource<AuthResult>()
            val failure = IllegalStateException("synthetic late credential failure")
            every { firebase.signInWithCredential(any()) } answers { entered.complete(Unit); task.task }
            val done = CompletableDeferred<Result<com.notepay.domain.model.AuthUser>>()
            val old = launch { done.complete(repository.signInWithGoogle("synthetic-id-token")) }
            entered.await()
            val newer = authority.open(authority.beginBoundary(), LedgerAuthority.VerifiedActor(b, "synthetic"))
            task.setException(failure)
            val reported = checkNotNull(done.await().exceptionOrNull())
            // Coroutine stacktrace recovery may copy the same failure to preserve
            // asynchronous stack. Verify its type/message and original causal identity.
            assertEquals(failure.javaClass, reported.javaClass)
            assertEquals(failure.message, reported.message)
            assertTrue(generateSequence(reported) { it.cause }.any { it === failure })
            old.join()
            assertSame(newer, authority.permit.value)
            assertEquals("ACCOUNT:$b", authority.permit.value?.accountScope)
        }
    }

    @Test
    fun failedSignOutWithoutStatusCallbackRestoresLocalAndExplicitRetryDoesNotOverrideDurableRestore() = runBlocking {
        val failure = IllegalStateException("synthetic signout failure")
        every { firebase.signOut() } throws failure
        assertSame(failure, repository.signOut().exceptionOrNull())
        assertNull(checkNotNull(authority.permit.value).accountScope)

        authority.beginBoundary()
        assertTrue(repository.retryLedgerAdmission())
        val epoch = checkNotNull(authority.permit.value).epoch
        authority.beginBoundary()
        val pendingEpoch = UUID.randomUUID().toString()
        assertEquals(1, database.ledgerControlDao().markLedgerCommitted(
            epoch, pendingEpoch, UUID.randomUUID().toString(), "synthetic-required-settings",
        ))
        assertFalse(repository.retryLedgerAdmission())
        assertNull(authority.permit.value)
        assertEquals("LEDGER_COMMITTED", database.ledgerControlDao().read()?.phase)
        assertEquals(pendingEpoch, database.ledgerControlDao().read()?.epoch)
    }

    @Test
    fun newSharedAuthorIgnoresUnboundInputAndExistingAuthorLabelRemainsImmutable() = runBlocking {
        authority.open(authority.beginBoundary(), LedgerAuthority.VerifiedActor(a, "synthetic"))
        val sync = SharedWalletSyncCoordinator(
            RuntimeEnvironment.getApplication(), authority, OwnedOutboxQueue(database, authority, Json),
            TransactionMapper(), database,
        )
        val wallet = Wallet.default().copy(
            id = 1, isShared = true, remoteId = UUID.randomUUID().toString(), sharedRole = SharedWalletRole.OWNER,
        )
        val incoming = Transaction(
            amount = Money(100L), type = TransactionType.EXPENSE, category = Category.FOOD,
            note = "fixture", occurredAt = Instant.fromEpochMilliseconds(1_000L),
            walletId = wallet.id, createdByName = "unbound-name",
        )
        val fresh = sync.prepareTransactionForUpsert(wallet, incoming, null, 2_000L)
        assertEquals(a.toString(), fresh.createdByUserId)
        assertNull(fresh.createdByName)
        val existing = fresh.copy(id = 8L, createdByName = "stored-author-label")
        val edited = sync.prepareTransactionForUpsert(wallet, existing.copy(createdByName = "unbound-new-label"), existing, 3_000L)
        assertEquals("stored-author-label", edited.createdByName)
        assertEquals(a.toString(), edited.createdByUserId)
    }

    @Test
    fun actualPendingCountUsesOnlyCurrentVisibleActor() = runBlocking {
        withTimeout(15_000L) {
            suspend fun seed(permit: LedgerAuthority.Permit, count: Int) {
                authority.transact(permit) {
                    val remote = UUID.randomUUID().toString()
                    val wallet = Wallet.default().copy(
                        isShared = true, remoteId = remote, syncStatus = SyncStatus.SYNCED,
                        sharedRole = SharedWalletRole.OWNER,
                    )
                    val dao = database.scopedLedgerDao()
                    dao.insertWallet(WalletMapper().toEntity(wallet).copy(scopeKey = checkNotNull(permit.accountScope)))
                    repeat(count) {
                        dao.insertOutbox(SyncOutboxEntity(
                            operationId = UUID.randomUUID().toString(),
                            entityType = SyncOutboxEntity.ENTITY_TYPE_TRANSACTION, entityId = it.toString(),
                            walletRemoteId = remote, action = SyncOutboxEntity.ACTION_UPSERT,
                            payloadJson = "{}", createdAtEpochMs = 1L, updatedAtEpochMs = 1L,
                            scopeKey = checkNotNull(permit.accountScope),
                        ))
                    }
                }
            }
            val cloud = SharedWalletRepositoryImpl(
                mockk(), authority, mockk(), mockk(), mockk(), mockk(), WalletMapper(), database, Dispatchers.IO,
            )
            val pa = authority.open(authority.beginBoundary(), LedgerAuthority.VerifiedActor(a, "synthetic"))
            seed(pa, 1)
            val changes = Channel<Int>(Channel.UNLIMITED)
            val collector = launch { cloud.observePendingSyncCount().collect { changes.send(it) } }
            try {
                assertEquals(1, changes.receive())
                authority.beginBoundary()
                assertEquals(0, changes.receive())
                val pb = authority.open(authority.beginBoundary(), LedgerAuthority.VerifiedActor(b, "synthetic"))
                seed(pb, 2)
                var observed: Int
                do {
                    observed = changes.receive()
                    assertTrue("No A's count after actor boundary", observed == 0 || observed == 2)
                } while (observed == 0)
                assertEquals(2, observed)
                assertNotNull(authority.permit.value)
            } finally {
                collector.cancelAndJoin()
                changes.close()
            }
        }
    }
}
