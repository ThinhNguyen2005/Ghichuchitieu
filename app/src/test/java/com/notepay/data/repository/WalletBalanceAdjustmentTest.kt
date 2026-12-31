package com.notepay.data.repository

import androidx.room.Room
import androidx.room.withTransaction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import com.google.common.truth.Truth.assertThat
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.LedgerAuthority
import com.notepay.data.local.ScopedWalletAccess
import kotlinx.coroutines.runBlocking
import java.util.UUID
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import com.notepay.data.mapper.WalletMapper
import com.notepay.domain.money.Money
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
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
class WalletBalanceAdjustmentTest {
    private lateinit var database: NotePayDatabase
    private lateinit var repository: WalletRepositoryImpl
    private lateinit var authority: LedgerAuthority
    private val actor = UUID.fromString("11111111-1111-4111-8111-111111111111")

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), NotePayDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(NotePayDatabase.LEDGER_CONTROL_CREATE_CALLBACK)
            .build()
        authority = LedgerAuthority(database, Dispatchers.IO)
        runBlocking { authority.open(authority.beginBoundary(), LedgerAuthority.VerifiedActor(actor, "synthetic-test")) }
        repository = WalletRepositoryImpl(
            access = ScopedWalletAccess(database, authority),
            mapper = WalletMapper(),
            dispatcher = Dispatchers.IO,
        )
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun `adjustment reads current ledger including transfers and changes only initial balance`() = runTest {
        val wallet = wallet(1L, 100L)
        val other = wallet(2L, 999L)
        database.walletDao().upsert(wallet)
        database.walletDao().upsert(other)
        val entries = listOf(
            entry(1L, 1L, 50L, "INCOME"),
            entry(2L, 1L, 20L, "EXPENSE"),
            entry(3L, 1L, 10L, "EXPENSE").copy(isInternalTransfer = true, transferGroupId = "qa-transfer"),
            entry(4L, 2L, 10L, "INCOME").copy(isInternalTransfer = true, transferGroupId = "qa-transfer"),
            entry(5L, 1L, 500L, "EXPENSE").copy(deletedAtEpochMs = 2_000L),
            entry(6L, 2L, 100L, "INCOME"),
        )
        for (row in entries.filter { it.id != 2L }) database.transactionDao().upsert(row)
        assertThat(repository.getById(1L)?.initialBalance).isEqualTo(Money(100L))
        // A relevant expense arrives after a UI could have read the wallet/ledger.
        database.transactionDao().upsert(entries.single { it.id == 2L })
        repository.adjustPersonalBalance(1L, "VND", Money(150L))

        assertThat(database.walletDao().getById(1L)).isEqualTo(wallet.copy(initialBalanceCents = 130L))
        assertThat(database.walletDao().getById(2L)).isEqualTo(other)
        assertEntriesUnchanged(entries)
        // Retrying the same target against unchanged ledger is idempotent.
        repository.adjustPersonalBalance(1L, "VND", Money(150L))
        assertThat(database.walletDao().getById(1L)).isEqualTo(wallet.copy(initialBalanceCents = 130L))
        assertEntriesUnchanged(entries)
    }

    @Test
    fun `upper and lower initial balance overflow roll back without changing any entries`() = runTest {
        val upper = wallet(1L, Long.MAX_VALUE - 5L)
        val lower = wallet(2L, Long.MIN_VALUE + 5L)
        database.walletDao().upsert(upper)
        database.walletDao().upsert(lower)
        val entries = listOf(entry(1L, 1L, 5L, "EXPENSE"), entry(2L, 2L, 5L, "INCOME"))
        for (row in entries) database.transactionDao().upsert(row)

        assertFailsWith<ArithmeticException> {
            repository.adjustPersonalBalance(1L, "VND", Money(Long.MAX_VALUE))
        }
        assertFailsWith<ArithmeticException> {
            repository.adjustPersonalBalance(2L, "VND", Money(Long.MIN_VALUE))
        }
        assertThat(database.walletDao().getById(1L)).isEqualTo(upper)
        assertThat(database.walletDao().getById(2L)).isEqualTo(lower)
        assertEntriesUnchanged(entries)
    }

    @Test
    fun `exact representable final value succeeds even when individual ledger totals exceed Long`() = runTest {
        val wallet = wallet(1L, -Long.MAX_VALUE)
        database.walletDao().upsert(wallet)
        val entries = listOf(
            entry(1L, 1L, Long.MAX_VALUE, "INCOME"),
            entry(2L, 1L, Long.MAX_VALUE, "INCOME"),
            entry(3L, 1L, Long.MAX_VALUE, "EXPENSE"),
            entry(4L, 1L, Long.MAX_VALUE, "EXPENSE"),
        )
        for (row in entries) database.transactionDao().upsert(row)

        repository.adjustPersonalBalance(1L, "VND", Money(Long.MAX_VALUE))
        assertThat(database.walletDao().getById(1L)).isEqualTo(wallet.copy(initialBalanceCents = Long.MAX_VALUE))
        assertEntriesUnchanged(entries)
    }

    @Test
    fun `currency change and nonlocal wallet are rejected before any write`() = runTest {
        val local = wallet(1L, 100L)
        val shared = wallet(2L, 200L).copy(
            isShared = true, remoteId = "qa-remote", syncStatus = "SYNCED", sharedRole = "OWNER",
            scopeKey = "ACCOUNT:$actor",
        )
        val cash = wallet(3L, 300L).copy(walletType = "CASH")
        database.walletDao().upsert(local)
        database.walletDao().upsert(shared)
        database.walletDao().upsert(cash)
        val entries = listOf(entry(1L, 1L, 50L, "INCOME"), entry(2L, 2L, 50L, "INCOME").copy(scopeKey = "ACCOUNT:$actor"))
        for (row in entries) database.transactionDao().upsert(row)

        assertFailsWith<IllegalArgumentException> { repository.adjustPersonalBalance(1L, "USD", Money(150L)) }
        assertFailsWith<IllegalArgumentException> { repository.adjustPersonalBalance(2L, "VND", Money(250L)) }
        assertFailsWith<IllegalArgumentException> { repository.adjustPersonalBalance(3L, "VND", Money(350L)) }
        assertFailsWith<IllegalArgumentException> { repository.adjustPersonalBalance(99L, "VND", Money(250L)) }
        assertThat(database.walletDao().getById(1L)).isEqualTo(local)
        assertThat(database.walletDao().getById(2L)).isEqualTo(shared)
        assertThat(database.walletDao().getById(3L)).isEqualTo(cash)
        assertThat(database.walletDao().getById(99L)).isNull()
        assertEntriesUnchanged(entries)
    }

    @Test
    fun `invalid persisted ledger type or amount rejects adjustment`() = runTest {
        val first = wallet(1L, 100L)
        val second = wallet(2L, 200L)
        database.walletDao().upsert(first)
        database.walletDao().upsert(second)
        val entries = listOf(entry(1L, 1L, 50L, "INVALID"), entry(2L, 2L, -50L, "INCOME"))
        for (row in entries) database.transactionDao().upsert(row)

        assertFailsWith<IllegalArgumentException> { repository.adjustPersonalBalance(1L, "VND", Money(150L)) }
        assertFailsWith<IllegalArgumentException> { repository.adjustPersonalBalance(2L, "VND", Money(250L)) }
        assertThat(database.walletDao().getById(1L)).isEqualTo(first)
        assertThat(database.walletDao().getById(2L)).isEqualTo(second)
        assertEntriesUnchanged(entries)
    }

    @Test
    fun `unverified transaction linked to local wallet blocks adjustment without deleting it`() = runTest {
        val original = wallet(1L, 100L)
        database.walletDao().upsert(original)
        val hidden = entry(1L, 1L, 50L, "INCOME").copy(scopeKey = "QUARANTINE")
        database.transactionDao().upsert(hidden)
        assertFailsWith<IllegalArgumentException> { repository.adjustPersonalBalance(1L, "VND", Money(150L)) }
        assertThat(database.walletDao().getById(1L)).isEqualTo(original)
        assertThat(database.transactionDao().getById(1L)).isEqualTo(hidden)
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
    }

    @Test
    fun `delayed old adjustment cannot change restored reused wallet id but fresh origin succeeds`() = runTest {
        val original = wallet(1L, 100L)
        database.walletDao().upsert(original)
        val old = requireNotNull(authority.permit.value)
        val ready = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val deferred = async {
            runCatching {
                authority.withOrigin(old) {
                    ready.complete(Unit)
                    release.await()
                    repository.adjustPersonalBalance(1L, "VND", Money(150L))
                }
            }
        }
        ready.await()
        val replacement = original.copy(initialBalanceCents = 999L, name = "Restored distinct wallet")
        val epoch = UUID.randomUUID().toString()
        val restoreId = UUID.randomUUID().toString()
        authority.withRestoreExclusive {
            database.withTransaction {
                database.walletDao().upsert(replacement)
                check(database.ledgerControlDao().markLedgerCommitted(old.epoch, epoch, restoreId, "{}") == 1)
                check(database.ledgerControlDao().markSettingsApplied(epoch, restoreId) == 1)
                check(database.ledgerControlDao().complete(epoch, restoreId) == 1)
            }
        }
        release.complete(Unit)
        assertThat(deferred.await().exceptionOrNull()).isInstanceOf(com.notepay.domain.model.StaleLedgerDraftException::class.java)
        assertThat(database.walletDao().getById(1L)).isEqualTo(replacement)
        val current = requireNotNull(authority.permit.value)
        assertThat(current.epoch).isEqualTo(epoch)
        authority.withOrigin(current) { repository.adjustPersonalBalance(1L, "VND", Money(1200L)) }
        assertThat(database.walletDao().getById(1L)).isEqualTo(replacement.copy(initialBalanceCents = 1200L))
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
    }

    @Test
    fun `wallet archived after target capture refuses delayed adjustment without writes`() = runTest {
        val original = wallet(1L, 100L)
        val other = wallet(2L, 200L)
        database.walletDao().upsert(original)
        database.walletDao().upsert(other)
        val entries = listOf(entry(1L, 1L, 50L, "INCOME"), entry(2L, 2L, 30L, "EXPENSE"))
        entries.forEach { database.transactionDao().upsert(it) }
        val displayed = requireNotNull(repository.getById(1L))
        assertThat(displayed.isArchived).isFalse()
        val origin = requireNotNull(authority.permit.value)
        // Same ledger epoch and actor: stale target must still be refused by
        // the current row archived guard rather than merely stale origin.
        val ready = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val result = async {
            runCatching {
                authority.withOrigin(origin) {
                    ready.complete(Unit)
                    release.await()
                    repository.adjustPersonalBalance(displayed.id, displayed.currencyCode, Money(150L))
                }
            }
        }
        ready.await()
        repository.setArchived(1L, true)
        val archived = requireNotNull(database.walletDao().getById(1L))
        assertThat(archived.isArchived).isTrue()
        release.complete(Unit)
        assertThat(result.await().exceptionOrNull()).isInstanceOf(IllegalArgumentException::class.java)
        assertThat(database.walletDao().getById(1L)).isEqualTo(archived)
        assertThat(database.walletDao().getById(2L)).isEqualTo(other)
        assertEntriesUnchanged(entries)

        repository.setArchived(1L, false)
        authority.withOrigin(origin) { repository.adjustPersonalBalance(1L, "VND", Money(175L)) }
        assertThat(database.walletDao().getById(1L)?.initialBalanceCents).isEqualTo(125L)
        assertThat(database.walletDao().getById(2L)).isEqualTo(other)
        assertEntriesUnchanged(entries)
    }

    private suspend fun assertEntriesUnchanged(entries: List<TransactionEntity>) {
        for (row in entries) assertThat(database.transactionDao().getById(row.id)).isEqualTo(row)
        assertThat(database.transactionDao().getAll()).containsExactlyElementsIn(entries.filter { it.deletedAtEpochMs == null })
        database.openHelper.readableDatabase.query("SELECT COUNT(*) FROM transactions").use { cursor ->
            assertThat(cursor.moveToFirst()).isTrue()
            assertThat(cursor.getInt(0)).isEqualTo(entries.size)
        }
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
    }

    private fun wallet(id: Long, initial: Long) = WalletEntity(
        id = id,
        name = "QA Wallet $id",
        initialBalanceCents = initial,
        iconKey = "investment",
        colorKey = "primary",
        createdAt = 1_000L,
        walletType = "FUND",
        budgetLimitCents = 10_000L,
        scopeKey = "LOCAL",
    )

    private fun entry(id: Long, walletId: Long, amount: Long, type: String) = TransactionEntity(
        id = id,
        walletId = walletId,
        amountCents = amount,
        type = type,
        category = "OTHER",
        note = "QA entry $id",
        occurredAt = 1_000L,
        createdAt = 1_000L,
        operationId = "qa-id-$id",
        scopeKey = "LOCAL",
    )
}
