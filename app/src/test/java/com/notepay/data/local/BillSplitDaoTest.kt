package com.notepay.data.local

import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.notepay.data.local.dao.BillSplitDao
import com.notepay.data.local.dao.TransactionDao
import com.notepay.data.local.dao.WalletDao
import com.notepay.data.local.entity.BillSplitEntity
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import com.notepay.data.mapper.BillSplitMapper
import com.notepay.data.repository.BillSplitRepositoryImpl
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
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
class BillSplitDaoTest {

    private lateinit var db: NotePayDatabase
    private lateinit var walletDao: WalletDao
    private lateinit var transactionDao: TransactionDao
    private lateinit var billSplitDao: BillSplitDao
    private lateinit var authority: LedgerAuthority
    private lateinit var epoch: String

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            NotePayDatabase::class.java,
        )
            .allowMainThreadQueries()
            .addCallback(NotePayDatabase.LEDGER_CONTROL_CREATE_CALLBACK)
            .build()
        walletDao = db.walletDao()
        transactionDao = db.transactionDao()
        billSplitDao = db.billSplitDao()
        authority = LedgerAuthority(db, Dispatchers.IO)
        epoch = runBlocking { authority.open(authority.beginBoundary()).epoch }
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun markAsPaid_returnsOneThenZeroAndPreservesOriginalPaidAt() = runTest {
        val txId = seedWalletAndTransaction()
        val splitId = billSplitDao.upsert(
            BillSplitEntity(
                scopeKey = "LOCAL",
                transactionId = txId,
                debtorName = "Minh",
                amountCents = 150_000_00L,
                isPaid = false,
                memoCode = "NP-MINH-1",
                createdAt = 1_000L,
            ),
        )

        val firstUpdate = billSplitDao.markAsPaid(id = splitId, paidAt = 5_000L)
        assertThat(firstUpdate).isEqualTo(1)

        val afterFirst = billSplitDao.getById(splitId)
        assertThat(afterFirst?.isPaid).isTrue()
        assertThat(afterFirst?.paidAt).isEqualTo(5_000L)

        val secondUpdate = billSplitDao.markAsPaid(id = splitId, paidAt = 9_000L)
        assertThat(secondUpdate).isEqualTo(0)

        val afterSecond = billSplitDao.getById(splitId)
        assertThat(afterSecond?.isPaid).isTrue()
        assertThat(afterSecond?.paidAt).isEqualTo(5_000L)
    }

    @Test
    fun deletingParentTransaction_cascadesToChildBillSplits() = runTest {
        val walletId = seedWallet()
        val tx1 = seedTransaction(walletId = walletId, note = "Lẩu nhóm")
        val tx2 = seedTransaction(walletId = walletId, note = "Cà phê")

        billSplitDao.upsertAll(
            listOf(
                BillSplitEntity(
                    scopeKey = "LOCAL",
                    transactionId = tx1,
                    debtorName = "An",
                    amountCents = 100_000_00L,
                    memoCode = "NP-TX1-A",
                    createdAt = 1_000L,
                ),
                BillSplitEntity(
                    scopeKey = "LOCAL",
                    transactionId = tx1,
                    debtorName = "Bình",
                    amountCents = 100_000_00L,
                    memoCode = "NP-TX1-B",
                    createdAt = 1_100L,
                ),
                BillSplitEntity(
                    scopeKey = "LOCAL",
                    transactionId = tx2,
                    debtorName = "Chi",
                    amountCents = 45_000_00L,
                    memoCode = "NP-TX2-C",
                    createdAt = 1_200L,
                ),
            ),
        )

        transactionDao.delete(tx1)

        assertThat(billSplitDao.observeByTransaction(tx1).first()).isEmpty()
        val remaining = billSplitDao.getAll()
        assertThat(remaining).hasSize(1)
        assertThat(remaining.single().memoCode).isEqualTo("NP-TX2-C")
    }

    @Test
    fun getByMemoCode_returnsExactMatchOrNull() = runTest {
        val txId = seedWalletAndTransaction()
        billSplitDao.upsertAll(
            listOf(
                BillSplitEntity(
                    scopeKey = "LOCAL",
                    transactionId = txId,
                    debtorName = "An",
                    amountCents = 50_000_00L,
                    memoCode = "NP-ALPHA",
                    createdAt = 1_000L,
                ),
                BillSplitEntity(
                    scopeKey = "LOCAL",
                    transactionId = txId,
                    debtorName = "Bình",
                    amountCents = 75_000_00L,
                    memoCode = "NP-BETA",
                    createdAt = 2_000L,
                ),
            ),
        )

        val matched = billSplitDao.getByMemoCode("NP-BETA")
        assertThat(matched).isNotNull()
        assertThat(matched?.debtorName).isEqualTo("Bình")
        assertThat(matched?.amountCents).isEqualTo(75_000_00L)
        assertThat(billSplitDao.getByMemoCode("NP-UNKNOWN")).isNull()
    }

    @Test
    fun observeUnpaidAndObservePaid_partitionAndOrderDescending() = runTest {
        val txId = seedWalletAndTransaction()
        billSplitDao.upsertAll(
            listOf(
                BillSplitEntity(
                    scopeKey = "LOCAL",
                    transactionId = txId,
                    debtorName = "Unpaid Old",
                    amountCents = 30_000_00L,
                    isPaid = false,
                    memoCode = "NP-U1",
                    createdAt = 1_000L,
                ),
                BillSplitEntity(
                    scopeKey = "LOCAL",
                    transactionId = txId,
                    debtorName = "Unpaid New",
                    amountCents = 40_000_00L,
                    isPaid = false,
                    memoCode = "NP-U2",
                    createdAt = 3_000L,
                ),
                BillSplitEntity(
                    scopeKey = "LOCAL",
                    transactionId = txId,
                    debtorName = "Paid Earlier",
                    amountCents = 50_000_00L,
                    isPaid = true,
                    memoCode = "NP-P1",
                    paidAt = 4_000L,
                    createdAt = 2_000L,
                ),
                BillSplitEntity(
                    scopeKey = "LOCAL",
                    transactionId = txId,
                    debtorName = "Paid Later",
                    amountCents = 60_000_00L,
                    isPaid = true,
                    memoCode = "NP-P2",
                    paidAt = 8_000L,
                    createdAt = 1_500L,
                ),
            ),
        )

        val unpaid = billSplitDao.observeUnpaid().first()
        assertThat(unpaid.map { it.memoCode }).containsExactly("NP-U2", "NP-U1").inOrder()

        val paid = billSplitDao.observePaid().first()
        assertThat(paid.map { it.memoCode }).containsExactly("NP-P2", "NP-P1").inOrder()
    }

    @Test
    fun createOnce_twoConcurrentSubmitsWriteOneGroupAndCorrectTotal() = runTest {
        val transactionId = seedWalletAndTransaction()
        val repository = BillSplitRepositoryImpl(com.notepay.data.local.ScopedBillSplitAccess(db,authority), BillSplitMapper(), db, Dispatchers.IO, authority)
        val amounts = listOf("An" to 1_000_000L, "Bình" to 2_000_000L)
        val entered = Channel<Unit>(capacity = 2)
        val start = CompletableDeferred<Unit>()
        val attempts = List(2) {
            async(Dispatchers.IO) {
                entered.send(Unit)
                start.await()
                repository.createOnce("same-request", epoch, transactionId, amounts)
            }
        }
        repeat(2) { entered.receive() }
        start.complete(Unit)

        assertThat(attempts.awaitAll()).containsExactly(true, true)
        val rows = billSplitDao.getAll()
        assertThat(rows.map { it.debtorName to it.amountCents }).containsExactlyElementsIn(amounts)
        assertThat(rows.sumOf { it.amountCents }).isEqualTo(3_000_000L)
        assertThat(billSplitDao.getCreateReceipt("same-request")).isNotNull()
    }

    @Test
    fun createOnce_childInsertFailureRollsBackReceiptAndRows_thenSameRequestRetries() = runTest {
        val transactionId = seedWalletAndTransaction()
        val repository = BillSplitRepositoryImpl(com.notepay.data.local.ScopedBillSplitAccess(db,authority), BillSplitMapper(), db, Dispatchers.IO, authority)
        val amounts = listOf("An" to 1_000_000L, "Bình" to 2_000_000L)
        db.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER fail_second_split BEFORE INSERT ON bill_splits
            WHEN NEW.debtor_name = 'Bình'
            BEGIN SELECT RAISE(ABORT, 'synthetic SQLite write error'); END
            """.trimIndent(),
        )

        assertFailsWith<SQLiteConstraintException> { repository.createOnce("failed-request", epoch, transactionId, amounts) }
        assertThat(billSplitDao.getAll()).isEmpty()
        assertThat(billSplitDao.getCreateReceipt("failed-request")).isNull()

        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_second_split")
        assertThat(repository.createOnce("failed-request", epoch, transactionId, amounts)).isTrue()
        assertThat(billSplitDao.getAll().sumOf { it.amountCents }).isEqualTo(3_000_000L)
        assertThat(billSplitDao.getAll()).hasSize(2)
    }

    @Test
    fun createOnce_distinctDraftsWithIdenticalNamesAmountsAndMemoRemainValid() = runTest {
        val transactionId = seedWalletAndTransaction()
        val repository = BillSplitRepositoryImpl(com.notepay.data.local.ScopedBillSplitAccess(db,authority), BillSplitMapper(), db, Dispatchers.IO, authority)
        val amounts = listOf("An" to 1_000_000L)
        assertThat(repository.createOnce("draft-a", epoch, transactionId, amounts)).isTrue()
        val firstId = billSplitDao.getAll().single().id
        assertThat(repository.createOnce("draft-b", epoch, transactionId, amounts)).isTrue()
        assertThat(repository.createOnce("draft-a", epoch, transactionId, listOf("An" to 2_000_000L))).isFalse()
        val rows = billSplitDao.getAll()
        assertThat(rows).hasSize(2)
        assertThat(rows.map { it.id }.toSet()).hasSize(2)
        assertThat(rows.map { it.memoCode }.toSet()).hasSize(1)
        assertThat(rows.sumOf { it.amountCents }).isEqualTo(2_000_000L)

        // A replay is not a new write, nor can it recreate an intentionally deleted receivable.
        billSplitDao.delete(firstId)
        assertThat(repository.createOnce("draft-a", epoch, transactionId, amounts)).isTrue()
        assertThat(billSplitDao.getAll()).hasSize(1)
    }

    @Test
    fun createOnce_committedReceiptRejectsSoftDeletedParentWithoutNewRows() = runTest {
        val transactionId = seedWalletAndTransaction()
        val repository = BillSplitRepositoryImpl(com.notepay.data.local.ScopedBillSplitAccess(db,authority), BillSplitMapper(), db, Dispatchers.IO, authority)
        val amounts = listOf("An" to 1_000_000L, "Bình" to 2_000_000L)
        val requestId = "committed-request"
        assertThat(repository.createOnce(requestId, epoch, transactionId, amounts)).isTrue()
        val originalRows = billSplitDao.getAll()
        val originalReceipt = requireNotNull(billSplitDao.getCreateReceipt(requestId))

        // The same operation against an active parent is still an idempotent replay.
        assertThat(repository.createOnce(requestId, epoch, transactionId, amounts)).isTrue()
        assertThat(billSplitDao.getAll()).containsExactlyElementsIn(originalRows)

        // Persist the same tombstone that the shared-transaction delete path writes.
        transactionDao.markSoftDeleted(
            id = transactionId,
            deletedAtEpochMs = 30_000L,
            updatedAtEpochMs = 30_000L,
            syncStatus = "SYNCED",
        )
        assertThat(transactionDao.getById(transactionId)?.deletedAtEpochMs).isEqualTo(30_000L)
        assertFailsWith<IllegalArgumentException> { repository.createOnce(requestId, epoch, transactionId, amounts) }
        assertThat(billSplitDao.getAll()).containsExactlyElementsIn(originalRows)
        assertThat(billSplitDao.getCreateReceipt(requestId)).isEqualTo(originalReceipt)
    }

    @Test
    fun createOnce_hardDeletedParentClearsReceiptAndCannotReplayAgainstMissingTransaction() = runTest {
        val transactionId = seedWalletAndTransaction()
        val repository = BillSplitRepositoryImpl(com.notepay.data.local.ScopedBillSplitAccess(db,authority), BillSplitMapper(), db, Dispatchers.IO, authority)
        val requestId = "deleted-request"
        val amounts = listOf("An" to 1_000_000L)
        assertThat(repository.createOnce(requestId, epoch, transactionId, amounts)).isTrue()
        assertThat(billSplitDao.getCreateReceipt(requestId)).isNotNull()

        transactionDao.delete(transactionId)
        assertThat(transactionDao.getById(transactionId)).isNull()
        assertThat(billSplitDao.getCreateReceipt(requestId)).isNull()
        assertThat(billSplitDao.getAll()).isEmpty()
        assertFailsWith<IllegalArgumentException> { repository.createOnce(requestId, epoch, transactionId, amounts) }
        assertThat(billSplitDao.getAll()).isEmpty()
        assertThat(billSplitDao.getCreateReceipt(requestId)).isNull()
    }

    @Test
    fun createOnce_rejectsExpenseReducedWhileEditingWithoutConsumingDraft() = runTest {
        val transactionId = seedWalletAndTransaction()
        val repository = BillSplitRepositoryImpl(com.notepay.data.local.ScopedBillSplitAccess(db,authority), BillSplitMapper(), db, Dispatchers.IO, authority)
        val amounts = listOf("An" to 1_000_000L)
        val original = requireNotNull(transactionDao.getById(transactionId))
        transactionDao.upsert(original.copy(amountCents = 500_000L))

        assertFailsWith<IllegalArgumentException> { repository.createOnce("stale-total", epoch, transactionId, amounts) }
        assertThat(billSplitDao.getAll()).isEmpty()
        assertThat(billSplitDao.getCreateReceipt("stale-total")).isNull()

        assertThat(repository.createOnce("stale-total", epoch, transactionId, listOf("An" to 500_000L))).isTrue()
        assertThat(billSplitDao.getAll().single().amountCents).isEqualTo(500_000L)
    }

    private suspend fun seedWallet(): Long = walletDao.upsert(
        WalletEntity(
            scopeKey = "LOCAL",
            name = "Tiền mặt",
            initialBalanceCents = 0L,
            iconKey = "cash",
            colorKey = "primary",
            isActive = true,
            createdAt = 1_000L,
        ),
    )

    private suspend fun seedTransaction(walletId: Long, note: String = "Bữa tối"): Long =
        transactionDao.upsert(
            TransactionEntity(
                scopeKey = "LOCAL",
                amountCents = 300_000_00L,
                type = "EXPENSE",
                category = "FOOD",
                note = note,
                occurredAt = 2_000L,
                walletId = walletId,
                createdAt = 2_000L,
            ),
        )

    private suspend fun seedWalletAndTransaction(): Long {
        val walletId = seedWallet()
        return seedTransaction(walletId)
    }
}
