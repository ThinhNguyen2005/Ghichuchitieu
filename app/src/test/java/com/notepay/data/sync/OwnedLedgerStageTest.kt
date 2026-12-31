package com.notepay.data.sync

import androidx.room.Room
import androidx.room.withTransaction
import com.notepay.data.local.LedgerAuthority
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.ScopedTransactionAccess
import com.notepay.data.local.ScopedWalletAccess
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.SyncOutboxEntity
import com.notepay.domain.model.OperationIdentifierUnavailableException
import com.notepay.data.local.entity.WalletEntity
import com.notepay.data.mapper.WalletMapper
import com.notepay.data.remote.supabase.dto.RemoteSharedTransactionDto
import com.notepay.data.remote.supabase.dto.RemoteSharedWalletDto
import com.notepay.domain.model.SharedWalletRole
import java.util.UUID
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Actual Room integration candidate; synthetic principal/remote DTO fixtures,
 * not a proof of real GoTrue/RLS or Android devices. Run as a gate before deployment.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class OwnedLedgerStageTest {
    private lateinit var database: NotePayDatabase
    private lateinit var authority: LedgerAuthority
    private lateinit var queue: OwnedOutboxQueue
    private lateinit var access: ScopedTransactionAccess
    private lateinit var owned: OwnedSharedLedger
    private val a = UUID.fromString("11111111-1111-4111-8111-111111111111")
    private val b = UUID.fromString("22222222-2222-4222-8222-222222222222")
    private val remoteWallet = "33333333-3333-4333-8333-333333333333"
    private val op = "44444444-4444-4444-8444-444444444444"
    private val remoteTx = "55555555-5555-4555-8555-555555555555"

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), NotePayDatabase::class.java)
            .addCallback(NotePayDatabase.LEDGER_CONTROL_CREATE_CALLBACK).allowMainThreadQueries().build()
        authority = LedgerAuthority(database, Dispatchers.IO)
        queue = OwnedOutboxQueue(database, authority, Json)
        access = ScopedTransactionAccess(database, authority, queue)
        owned = OwnedSharedLedger(database, authority, WalletMapper())
    }

    @After fun tearDown() { database.close() }

    private suspend fun actor(id: UUID): LedgerAuthority.Permit =
        authority.open(authority.beginBoundary(), LedgerAuthority.VerifiedActor(id, "synthetic-not-a-real-token"))

    private suspend fun wallet(permit: LedgerAuthority.Permit, role: SharedWalletRole): WalletEntity =
        authority.transact(permit) {
            owned.upsertMembershipInTransaction(checkNotNull(permit.accountScope), OwnedSharedLedger.Membership(
                RemoteSharedWalletDto(remoteWallet, "Synthetic account wallet"), role,
            ))
        }

    private fun pending(walletId: Long, author: UUID, id: Long = 0L, amount: Long = 100L, version: Long = 1_000L) =
        TransactionEntity(
            id = id, amountCents = amount, type = "EXPENSE", category = "OTHER", note = "Synthetic",
            occurredAt = 1_000L, walletId = walletId, createdAt = 1_000L,
            operationId = op, syncStatus = "PENDING", createdByUserId = author.toString(),
            updatedAtEpochMs = version,
        )

    private fun remote(id: String = remoteTx, operation: String = op, updated: String = "2026-01-01T00:00:00Z") =
        RemoteSharedTransactionDto(
            id = id, operationId = operation, walletId = remoteWallet, createdBy = a.toString(),
            type = "EXPENSE", amountMinor = 100L, categoryId = "OTHER", occurredAt = "2026-01-01T00:00:00Z",
            updatedAt = updated,
        )

    @Test
    fun queueAtomicDedupAndOwnerCollision() = runTest {
        val leaseA = actor(a)
        val walletA = wallet(leaseA, SharedWalletRole.OWNER)
        val first = access.write { access.upsert(pending(walletA.id,a)) }
        access.write { access.upsert(pending(walletA.id,a,first,amount=200L,version=2_000L)) }
        val dao = database.scopedLedgerDao()
        val before = checkNotNull(dao.getOwnedOutbox(checkNotNull(leaseA.accountScope),op))
        assertEquals(200L, dao.getOwnedOperation(checkNotNull(leaseA.accountScope),op)?.amountCents)
        val leaseB = actor(b)
        val walletB = wallet(leaseB, SharedWalletRole.OWNER)
        assertFailsWith<OperationIdentifierUnavailableException> {
            access.write { access.upsert(pending(walletB.id,b)) }
        }
        assertNull(dao.getOwnedOperation(checkNotNull(leaseB.accountScope),op))
        assertEquals(before, dao.getOwnedOutbox(checkNotNull(leaseA.accountScope),op))
        assertEquals(0, access.observeAll().first().size)
        assertFails { authority.transact(leaseA) { error("old write must not execute") } }
    }

    @Test
    fun remoteCachedIdentityAndOrphanedLegacyQueueReserveWithoutDisclosingOwner() = runTest {
        val aLease = actor(a)
        val walletA = wallet(aLease, SharedWalletRole.OWNER)
        owned.applyVerifiedPage(aLease, walletA, null, listOf(remote()))
        val dao = database.scopedLedgerDao()
        val scopeA = checkNotNull(aLease.accountScope)
        val rowA = checkNotNull(dao.getOwnedOperation(scopeA, op))
        assertTrue(database.syncOutboxDao().getAll().isEmpty())
        val bLease = actor(b)
        val walletB = wallet(bLease, SharedWalletRole.OWNER)
        val scopeB = checkNotNull(bLease.accountScope)
        val refused = assertFailsWith<OperationIdentifierUnavailableException> {
            access.write { access.upsert(pending(walletB.id, b)) }
        }
        assertEquals("Operation identifier unavailable", refused.message)
        assertNull(dao.getOwnedOperation(scopeB, op))
        assertEquals(rowA, dao.getOwnedOperation(scopeA, op))
        assertTrue(access.observeAll().first().isEmpty())

        val orphanId = "dddddddd-4444-4444-8444-dddddddddddd"
        val orphan = SyncOutboxEntity(
            operationId = orphanId, entityType = "TRANSACTION", entityId = "unknown", walletRemoteId = "unknown",
            action = "UPSERT", payloadJson = "{}", createdAtEpochMs = 1L, updatedAtEpochMs = 1L,
            scopeKey = "QUARANTINE",
        )
        database.syncOutboxDao().upsert(orphan)
        assertFailsWith<OperationIdentifierUnavailableException> {
            access.write { access.upsert(pending(walletB.id,b).copy(operationId=orphanId)) }
        }
        assertNull(dao.getOwnedOperation(scopeB, orphanId))
        assertEquals(listOf(orphan), database.syncOutboxDao().getAll())
        assertEquals(rowA, dao.getOwnedOperation(scopeA, op))
    }

    @Test
    fun cachedSameProviderRowCanBeReadByTwoVerifiedMembersButQueuedEditCannotReplaceOtherScope() = runTest {
        val aLease = actor(a)
        val walletA = wallet(aLease, SharedWalletRole.OWNER)
        owned.applyVerifiedPage(aLease, walletA, null, listOf(remote()))
        val scopeA = checkNotNull(aLease.accountScope)
        val dao = database.scopedLedgerDao()
        val aRow = checkNotNull(dao.getOwnedOperation(scopeA, op))
        val bLease = actor(b)
        val walletB = wallet(bLease, SharedWalletRole.OWNER)
        owned.applyVerifiedPage(bLease, walletB, null, listOf(remote()))
        val scopeB = checkNotNull(bLease.accountScope)
        val bRow = checkNotNull(dao.getOwnedOperation(scopeB, op))
        assertEquals(aRow.remoteId, bRow.remoteId)
        assertTrue(aRow.id != bRow.id)

        actor(a)
        access.write {
            access.upsert(aRow.copy(amountCents=200L,syncStatus="PENDING",updatedAtEpochMs=aRow.updatedAtEpochMs+1))
        }
        val pendingA = checkNotNull(dao.getOwnedOperation(scopeA,op))
        val outboxA = checkNotNull(dao.getOwnedOutbox(scopeA,op))
        actor(b)
        assertFailsWith<OperationIdentifierUnavailableException> {
            access.write {
                access.upsert(bRow.copy(amountCents=300L,syncStatus="PENDING",updatedAtEpochMs=bRow.updatedAtEpochMs+1))
            }
        }
        assertEquals(bRow, dao.getOwnedOperation(scopeB,op))
        assertEquals(pendingA, dao.getOwnedOperation(scopeA,op))
        assertEquals(outboxA, dao.getOwnedOutbox(scopeA,op))
        assertNull(dao.getOwnedOutbox(scopeB,op))
    }

    @Test
    fun personalOfflineAndWithheldMembershipPreserveRowsAndHideAccount() = runTest {
        val lease = actor(a)
        val shared = wallet(lease, SharedWalletRole.OWNER)
        access.write { access.upsert(pending(shared.id,a)) }
        val personal = ScopedWalletAccess(database,authority).upsertLocal(
            WalletEntity(name="Local",initialBalanceCents=0L,iconKey="cash",colorKey="green",createdAt=1L),
        )
        owned.commitMemberships(lease,emptyList())
        assertEquals(listOf(personal),ScopedWalletAccess(database,authority).observeAll().first().map{it.id})
        assertNotNull(database.scopedLedgerDao().getOwnedOperation(checkNotNull(lease.accountScope),op))
        assertEquals(1,database.scopedLedgerDao().countUnresolvedOwned(checkNotNull(lease.accountScope)))
        authority.open(authority.beginBoundary())
        assertNotNull(ScopedWalletAccess(database,authority).getById(personal))
        assertNull(ScopedWalletAccess(database,authority).getById(shared.id))
    }

    @Test
    fun viewerCannotWriteAndCrossWalletOwnershipCannotMoveTransaction() = runTest {
        val lease = actor(a)
        val viewer = wallet(lease, SharedWalletRole.VIEWER)
        assertFails { access.write { access.upsert(pending(viewer.id,a)) } }
        assertNull(database.scopedLedgerDao().getOwnedOperation(checkNotNull(lease.accountScope),op))
        assertEquals(0,database.scopedLedgerDao().countUnresolvedOwned(checkNotNull(lease.accountScope)))
    }

    @Test
    fun pageRollbackRetainsLastCommittedCursorAndPendingLocalVersion() = runTest {
        val lease = actor(a)
        val wallet = wallet(lease, SharedWalletRole.OWNER)
        val first = remote()
        owned.applyVerifiedPage(lease,wallet,null,listOf(first))
        val key = checkNotNull(lease.accountScope)
        val before = database.sharedSyncCursorDao().read(key,remoteWallet)
        assertNotNull(before)
        val next = "66666666-6666-4666-8666-666666666666"
        assertFails {
            owned.applyVerifiedPage(lease,wallet,remoteTx,listOf(
                remote(next,"77777777-7777-4777-8777-777777777777"),
                remote("88888888-8888-4888-8888-888888888888","99999999-9999-4999-8999-999999999999","invalid"),
            ))
        }
        assertNull(database.scopedLedgerDao().getOwnedRemoteTransaction(key,next))
        assertEquals(before,database.sharedSyncCursorDao().read(key,remoteWallet))
        val tombstone = first.copy(deletedAt="2026-01-01T00:00:01Z")
        owned.applyVerifiedPage(lease,wallet,null,listOf(tombstone))
        owned.applyVerifiedPage(lease,wallet,null,listOf(first))
        assertNotNull(database.scopedLedgerDao().getOwnedRemoteTransaction(key,remoteTx)?.deletedAtEpochMs)
        assertTrue(access.observeAll().first().isEmpty())
    }

    @Test
    fun pendingEchoKeepsQueueAndStaleDualAckRollsBack() = runTest {
        val lease=actor(a)
        val wallet=wallet(lease,SharedWalletRole.OWNER)
        val id=access.write { access.upsert(pending(wallet.id,a)) }
        val scope=checkNotNull(lease.accountScope)
        owned.applyVerifiedPage(lease,wallet,null,listOf(remote()))
        val dao=database.scopedLedgerDao()
        val old=checkNotNull(dao.getOwnedOutbox(scope,op))
        access.write { access.upsert(pending(wallet.id,a,id,amount=200L,version=2_000L)) }
        assertFails {
            authority.transact(lease) {
                check(dao.acknowledgeTransaction(scope,a.toString(),lease.epoch,wallet.id,remoteWallet,id,op,
                    2_000L,null,remoteTx,a.toString(),null,3_000L)==1)
                check(dao.acknowledgeOutbox(scope,op,id.toString(),remoteWallet,old.action,old.payloadJson,
                    old.status,old.updatedAtEpochMs,old.retryCount,3_000L)==1)
            }
        }
        assertEquals("PENDING",dao.getOwnedOperation(scope,op)?.syncStatus)
        assertEquals(200L,dao.getOwnedOperation(scope,op)?.amountCents)
        assertFalse(dao.getOwnedOutbox(scope,op)?.payloadJson==old.payloadJson)
    }
    @Test
    fun exactCoordinatorDeleteAndRetryProtectIdentityAndViewer() = runTest {
        val lease=actor(a)
        val wallet=wallet(lease,SharedWalletRole.OWNER)
        val dao=database.scopedLedgerDao()
        val scope=checkNotNull(lease.accountScope)
        val domainWallet=WalletMapper().toDomain(wallet)
        val coordinator=SharedWalletSyncCoordinator(RuntimeEnvironment.getApplication(),authority,queue,
            com.notepay.data.mapper.TransactionMapper(),database)
        val id=access.write { access.upsert(pending(wallet.id,a,version=2_000L)) }
        assertTrue(coordinator.deleteSharedTransaction(domainWallet,id,1_500L))
        val deleted=checkNotNull(dao.getOwnedOperation(scope,op))
        assertEquals(1_500L,deleted.deletedAtEpochMs)
        assertTrue(deleted.updatedAtEpochMs>2_000L)
        assertEquals("DELETE",dao.getOwnedOutbox(scope,op)?.action)
        assertEquals(op,deleted.operationId)
        val viewer=wallet(lease,SharedWalletRole.VIEWER)
        val before=dao.getOwnedOutbox(scope,op)
        assertFails { coordinator.deleteSharedTransaction(WalletMapper().toDomain(viewer),id,5_000L) }
        assertEquals(before,dao.getOwnedOutbox(scope,op))
        assertEquals(deleted,dao.getOwnedOperation(scope,op))
    }

    @Test
    fun invalidRemoteFinancialFieldsAndForeignParentNeverCreateLedgerRows() = runTest {
        val lease=actor(a)
        val wallet=wallet(lease,SharedWalletRole.OWNER)
        val scope=checkNotNull(lease.accountScope)
        assertFails { owned.applyVerifiedPage(lease,wallet,null,listOf(remote().copy(amountMinor=0L))) }
        assertFails { owned.applyVerifiedPage(lease,wallet,null,listOf(remote().copy(type="UNKNOWN"))) }
        assertFails { owned.applyVerifiedPage(lease,wallet,null,listOf(remote().copy(walletId=b.toString()))) }
        assertNull(database.scopedLedgerDao().getOwnedRemoteTransaction(scope,remoteTx))
        assertNull(database.sharedSyncCursorDao().read(scope,remoteWallet))
        assertTrue(access.observeAll().first().isEmpty())
    }

    @Test
    fun oldOriginEditDeleteAndUndoCannotTouchReusedIdAfterRestore() = runTest {
        val old=authority.open(authority.beginBoundary())
        val walletAccess=ScopedWalletAccess(database,authority)
        val walletId=walletAccess.upsertLocal(WalletEntity(
            name="Old local",initialBalanceCents=0L,iconKey="cash",colorKey="green",createdAt=1L,
        ))
        val original=TransactionEntity(
            amountCents=100L,type="EXPENSE",category="OTHER",note="Old",occurredAt=1_000L,
            walletId=walletId,createdAt=1_000L,
        )
        val transactionId=access.write { access.upsert(original) }
        val ready=kotlinx.coroutines.channels.Channel<Unit>(3)
        val release=kotlinx.coroutines.CompletableDeferred<Unit>()
        val stale=listOf<suspend () -> Unit>(
            { access.write { access.upsert(original.copy(id=transactionId,note="Stale edit")); Unit } },
            { access.write { access.delete(transactionId) } },
            { access.write { access.upsert(original.copy(id=0L,note="Stale undo")); Unit } },
        ).map { action ->
            async {
                runCatching {
                    authority.withOrigin(old) {
                        ready.send(Unit); release.await()
                        action()
                    }
                }
            }
        }
        repeat(3) { ready.receive() }
        val epoch=old.epoch
        val nextEpoch=UUID.randomUUID().toString()
        val restoreId=UUID.randomUUID().toString()
        authority.withRestoreExclusive {
            database.withTransaction {
                database.transactionDao().delete(transactionId)
                database.scopedLedgerDao().insertTransaction(original.copy(
                    id=transactionId,scopeKey="LOCAL",note="Restored different row",amountCents=999L,
                ))
                check(database.ledgerControlDao().markLedgerCommitted(epoch,nextEpoch,restoreId,"{}")==1)
                check(database.ledgerControlDao().markSettingsApplied(nextEpoch,restoreId)==1)
                check(database.ledgerControlDao().complete(nextEpoch,restoreId)==1)
            }
        }
        release.complete(Unit)
        stale.forEach { assertTrue(it.await().isFailure) }
        val rows=access.observeAll().first()
        assertEquals(1,rows.size)
        assertEquals("Restored different row",rows.single().note)
        assertEquals(999L,rows.single().amountCents)
        assertTrue(database.syncOutboxDao().getAll().isEmpty())
        val current=checkNotNull(authority.permit.value)
        assertEquals(nextEpoch,current.epoch)
        authority.withOrigin(current) { access.write { access.upsert(rows.single().copy(note="Current edit")) } }
        assertEquals("Current edit",access.observeAll().first().single().note)
    }

    @Test
    fun delayedRestorePickerAndLocalSettingsRejectBeforeNewLedgerSideEffect() = runTest {
        val old = authority.open(authority.beginBoundary())
        val ready = kotlinx.coroutines.channels.Channel<Unit>(2)
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        var restoreInvoked = false
        var settingsInvoked = false
        val delayedRestore = async {
            runCatching {
                authority.withOrigin(old) {
                    ready.send(Unit)
                    release.await()
                    authority.withRestoreExclusive { restoreInvoked = true }
                }
            }
        }
        val delayedSettings = async {
            runCatching {
                authority.withOrigin(old) {
                    ready.send(Unit)
                    release.await()
                    authority.mutateLocalSettings { settingsInvoked = true }
                }
            }
        }
        repeat(2) { ready.receive() }
        val nextEpoch = UUID.randomUUID().toString()
        val restoreId = UUID.randomUUID().toString()
        authority.withRestoreExclusive {
            database.withTransaction {
                check(database.ledgerControlDao().markLedgerCommitted(old.epoch,nextEpoch,restoreId,"{}")==1)
                check(database.ledgerControlDao().markSettingsApplied(nextEpoch,restoreId)==1)
                check(database.ledgerControlDao().complete(nextEpoch,restoreId)==1)
            }
        }
        val current = checkNotNull(authority.permit.value)
        release.complete(Unit)
        assertTrue(delayedRestore.await().isFailure)
        assertTrue(delayedSettings.await().isFailure)
        assertFalse(restoreInvoked)
        assertFalse(settingsInvoked)
        assertTrue(authority.permit.value === current)
        assertEquals(nextEpoch, database.ledgerControlDao().read()?.epoch)
        authority.withOrigin(current) { authority.mutateLocalSettings { settingsInvoked = true } }
        assertTrue(settingsInvoked)
    }

    @Test
    fun accountTransferRejectedBeforeEitherLegOrOutboxAndLocalFallbackStaysSelected() = runTest {
        val lease=actor(a)
        val shared=wallet(lease,SharedWalletRole.OWNER)
        val wallets=ScopedWalletAccess(database,authority)
        val personal=wallets.upsertLocal(WalletEntity(
            name="Local",initialBalanceCents=0L,iconKey="cash",colorKey="green",createdAt=1L,isActive=true,
        ))
        wallets.setActive(shared.id)
        assertTrue(checkNotNull(database.scopedLedgerDao().getWallet(null,personal)).isActive)
        assertFails {
            access.write { access.upsert(pending(shared.id,a).copy(isInternalTransfer=true,transferGroupId="pair")) }
        }
        assertTrue(access.observeAll().first().isEmpty())
        assertEquals(0,database.scopedLedgerDao().countUnresolvedOwned(checkNotNull(lease.accountScope)))
        authority.open(authority.beginBoundary())
        assertEquals(personal,wallets.observeAll().first().single().id)
        assertTrue(wallets.observeAll().first().single().isActive)
    }

}
