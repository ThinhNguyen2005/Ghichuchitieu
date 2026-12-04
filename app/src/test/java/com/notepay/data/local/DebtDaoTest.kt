package com.notepay.data.local

import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.notepay.data.local.dao.DebtDao
import com.notepay.data.local.dao.TransactionDao
import com.notepay.data.local.dao.WalletDao
import com.notepay.data.local.entity.DebtEntity
import com.notepay.data.local.entity.DebtPaymentEntity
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
class DebtDaoTest {

    private lateinit var db: NotePayDatabase
    private lateinit var walletDao: WalletDao
    private lateinit var transactionDao: TransactionDao
    private lateinit var debtDao: DebtDao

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
        debtDao = db.debtDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun deletingDebt_cascadesToChildDebtPayments() = runTest {
        val debt1 = debtDao.insertDebt(
            DebtEntity(
                personName = "An",
                type = "LEND",
                originalAmountCents = 1_000_000_00L,
                createdAt = 1_000L,
            ),
        )
        val debt2 = debtDao.insertDebt(
            DebtEntity(
                personName = "Bình",
                type = "BORROW",
                originalAmountCents = 500_000_00L,
                createdAt = 2_000L,
            ),
        )

        debtDao.insertPayment(DebtPaymentEntity(debtId = debt1, amountCents = 300_000_00L, paidAt = 1_500L))
        debtDao.insertPayment(DebtPaymentEntity(debtId = debt1, amountCents = 200_000_00L, paidAt = 1_800L))
        val survivingPaymentId = debtDao.insertPayment(
            DebtPaymentEntity(debtId = debt2, amountCents = 100_000_00L, paidAt = 2_500L),
        )

        debtDao.deleteDebtById(debt1)

        assertThat(debtDao.getPaymentsByDebtId(debt1)).isEmpty()
        val allPayments = debtDao.getAllPayments()
        assertThat(allPayments.map { it.id }).containsExactly(survivingPaymentId)
    }

    @Test
    fun deletingWalletAndTransaction_setsForeignKeysToNullWithoutDeletingDebtOrPayment() = runTest {
        val walletId = walletDao.upsert(
            WalletEntity(
                name = "Vietcombank",
                initialBalanceCents = 0L,
                iconKey = "bank",
                colorKey = "primary",
                isActive = true,
                createdAt = 1_000L,
            ),
        )
        val txId = transactionDao.upsert(
            TransactionEntity(
                amountCents = 250_000_00L,
                type = "INCOME",
                category = "OTHER",
                note = "Trả nợ đợt 1",
                occurredAt = 2_000L,
                walletId = walletId,
                createdAt = 2_000L,
            ),
        )
        val debtId = debtDao.insertDebt(
            DebtEntity(
                personName = "Cường",
                type = "LEND",
                originalAmountCents = 500_000_00L,
                walletId = walletId,
                createdAt = 1_500L,
            ),
        )
        val paymentId = debtDao.insertPayment(
            DebtPaymentEntity(
                debtId = debtId,
                amountCents = 250_000_00L,
                walletId = walletId,
                paidAt = 2_000L,
                transactionId = txId,
            ),
        )

        transactionDao.delete(txId)
        val paymentAfterTxDelete = debtDao.getPaymentById(paymentId)
        assertThat(paymentAfterTxDelete).isNotNull()
        assertThat(paymentAfterTxDelete?.transactionId).isNull()

        walletDao.delete(walletId)
        val debtAfterWalletDelete = debtDao.getById(debtId)
        assertThat(debtAfterWalletDelete).isNotNull()
        assertThat(debtAfterWalletDelete?.walletId).isNull()
    }

    @Test
    fun observeAllWithPayments_ordersUnsettledFirstThenCreatedAtDescAndAttachesPayments() = runTest {
        val settledNewest = debtDao.insertDebt(
            DebtEntity(
                personName = "Đã tất toán",
                type = "LEND",
                originalAmountCents = 200_000_00L,
                createdAt = 5_000L,
                isSettled = true,
            ),
        )
        val unsettledOlder = debtDao.insertDebt(
            DebtEntity(
                personName = "Nợ cũ",
                type = "BORROW",
                originalAmountCents = 400_000_00L,
                createdAt = 1_000L,
                isSettled = false,
            ),
        )
        val unsettledNewer = debtDao.insertDebt(
            DebtEntity(
                personName = "Nợ mới",
                type = "LEND",
                originalAmountCents = 600_000_00L,
                createdAt = 3_000L,
                isSettled = false,
            ),
        )

        debtDao.insertPayment(DebtPaymentEntity(debtId = unsettledNewer, amountCents = 100_000_00L, paidAt = 3_500L))
        debtDao.insertPayment(DebtPaymentEntity(debtId = unsettledNewer, amountCents = 150_000_00L, paidAt = 3_900L))

        val result = debtDao.observeAllWithPayments().first()
        assertThat(result.map { it.debt.id })
            .containsExactly(unsettledNewer, unsettledOlder, settledNewest)
            .inOrder()
        assertThat(result.first().payments.map { it.amountCents })
            .containsExactly(100_000_00L, 150_000_00L)
        assertThat(result[1].payments).isEmpty()
    }

    @Test
    fun getDebtsDueInRange_returnsOnlyUnsettledDebtsWithinInclusiveBounds() = runTest {
        val start = 10_000L
        val end = 20_000L

        val atStart = debtDao.insertDebt(
            DebtEntity(personName = "At Start", type = "LEND", originalAmountCents = 100L, createdAt = 1L, dueDate = start, isSettled = false),
        )
        val inside = debtDao.insertDebt(
            DebtEntity(personName = "Inside", type = "BORROW", originalAmountCents = 200L, createdAt = 2L, dueDate = 15_000L, isSettled = false),
        )
        val atEnd = debtDao.insertDebt(
            DebtEntity(personName = "At End", type = "LEND", originalAmountCents = 300L, createdAt = 3L, dueDate = end, isSettled = false),
        )
        // Excluded cases: before start, after end, null due date, settled inside range.
        debtDao.insertDebt(
            DebtEntity(personName = "Before", type = "LEND", originalAmountCents = 400L, createdAt = 4L, dueDate = start - 1L, isSettled = false),
        )
        debtDao.insertDebt(
            DebtEntity(personName = "After", type = "LEND", originalAmountCents = 500L, createdAt = 5L, dueDate = end + 1L, isSettled = false),
        )
        debtDao.insertDebt(
            DebtEntity(personName = "No Due", type = "LEND", originalAmountCents = 600L, createdAt = 6L, dueDate = null, isSettled = false),
        )
        debtDao.insertDebt(
            DebtEntity(personName = "Settled", type = "LEND", originalAmountCents = 700L, createdAt = 7L, dueDate = 15_000L, isSettled = true),
        )

        val due = debtDao.getDebtsDueInRange(startMillis = start, endMillis = end)
        assertThat(due.map { it.id }).containsExactly(atStart, inside, atEnd)
    }
}
