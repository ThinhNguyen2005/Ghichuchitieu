package com.notepay.data.local

import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.notepay.data.local.dao.BillSplitDao
import com.notepay.data.local.dao.TransactionDao
import com.notepay.data.local.dao.WalletDao
import com.notepay.data.local.entity.BillSplitEntity
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class BillSplitDaoTest {

    private lateinit var db: NotePayDatabase
    private lateinit var walletDao: WalletDao
    private lateinit var transactionDao: TransactionDao
    private lateinit var billSplitDao: BillSplitDao

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            NotePayDatabase::class.java,
        )
            .allowMainThreadQueries()
            .build()
        walletDao = db.walletDao()
        transactionDao = db.transactionDao()
        billSplitDao = db.billSplitDao()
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
                    transactionId = tx1,
                    debtorName = "An",
                    amountCents = 100_000_00L,
                    memoCode = "NP-TX1-A",
                    createdAt = 1_000L,
                ),
                BillSplitEntity(
                    transactionId = tx1,
                    debtorName = "Bình",
                    amountCents = 100_000_00L,
                    memoCode = "NP-TX1-B",
                    createdAt = 1_100L,
                ),
                BillSplitEntity(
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
                    transactionId = txId,
                    debtorName = "An",
                    amountCents = 50_000_00L,
                    memoCode = "NP-ALPHA",
                    createdAt = 1_000L,
                ),
                BillSplitEntity(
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
                    transactionId = txId,
                    debtorName = "Unpaid Old",
                    amountCents = 30_000_00L,
                    isPaid = false,
                    memoCode = "NP-U1",
                    createdAt = 1_000L,
                ),
                BillSplitEntity(
                    transactionId = txId,
                    debtorName = "Unpaid New",
                    amountCents = 40_000_00L,
                    isPaid = false,
                    memoCode = "NP-U2",
                    createdAt = 3_000L,
                ),
                BillSplitEntity(
                    transactionId = txId,
                    debtorName = "Paid Earlier",
                    amountCents = 50_000_00L,
                    isPaid = true,
                    memoCode = "NP-P1",
                    paidAt = 4_000L,
                    createdAt = 2_000L,
                ),
                BillSplitEntity(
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

    private suspend fun seedWallet(): Long = walletDao.upsert(
        WalletEntity(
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
