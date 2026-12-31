package com.notepay.data

import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.LedgerAuthority
import com.notepay.data.local.ScopedTransactionAccess
import com.notepay.data.local.ScopedWalletAccess
import kotlinx.coroutines.runBlocking
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import com.notepay.data.mapper.TransactionMapper
import com.notepay.data.mapper.WalletMapper
import com.notepay.data.repository.CategoryRepositoryImpl
import com.notepay.data.repository.TransactionRepositoryImpl
import com.notepay.data.repository.WalletRepositoryImpl
import com.notepay.domain.model.Category
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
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
import kotlin.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class TransferIntegrityTest {
    private lateinit var database: NotePayDatabase
    private lateinit var transactions: TransactionRepositoryImpl
    private lateinit var wallets: WalletRepositoryImpl

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, NotePayDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(NotePayDatabase.LEDGER_CONTROL_CREATE_CALLBACK)
            .build()

        val authority = LedgerAuthority(database, Dispatchers.IO)
        runBlocking { authority.open(authority.beginBoundary()) }
        transactions = TransactionRepositoryImpl(
            dao = ScopedTransactionAccess(database, authority, com.notepay.data.sync.OwnedOutboxQueue(database, authority, kotlinx.serialization.json.Json)),
            mapper = TransactionMapper(),
            database = database,
            categoryRepository = CategoryRepositoryImpl(context),
            context = context,
            dispatcher = Dispatchers.IO,
        )
        wallets = WalletRepositoryImpl(
            access = ScopedWalletAccess(database, authority),
            mapper = WalletMapper(),
            dispatcher = Dispatchers.IO,
        )
    }

    @After
    fun tearDown() = database.close()

    private suspend fun seedWallets(
        wallet1Currency: String = "VND",
        wallet2Currency: String = "VND",
    ) {
        val currencies = mapOf(1L to wallet1Currency, 2L to wallet2Currency)
        for (id in 1L..2L) {
            // These fixtures are explicitly device-owned personal wallets.
            database.walletDao().upsert(WalletEntity(
                scopeKey = "LOCAL",
                id = id,
                name = "Wallet $id",
                initialBalanceCents = 0,
                iconKey = "cash",
                colorKey = "primary",
                createdAt = 1_000,
                currencyCode = currencies.getValue(id),
            ))
        }
    }

    private fun transferPair(groupId: String = "transfer-1"): Pair<Transaction, Transaction> {
        val outgoing = Transaction(
            amount = Money(12_345),
            type = TransactionType.EXPENSE,
            category = Category.OTHER,
            note = "Send",
            occurredAt = Instant.fromEpochMilliseconds(1_000),
            walletId = 1,
            isInternalTransfer = true,
            transferGroupId = groupId,
        )
        return outgoing to outgoing.copy(
            type = TransactionType.INCOME,
            note = "Receive",
            walletId = 2,
        )
    }

    @Test
    fun deletingOneTransferLegRemovesBothAndProtectsWalletUntilDeletion() = runTest {
        seedWallets()
        val (outgoing, incoming) = transferPair()
        val (outgoingId, incomingId) = transactions.upsertTransferPair(outgoing, incoming)
        assertThat(outgoingId).isGreaterThan(0L)
        assertThat(incomingId).isGreaterThan(0L)

        assertThat(database.transactionDao().getByTransferGroupId("transfer-1")).hasSize(2)
        assertFailsWith<IllegalArgumentException> { wallets.delete(1) }

        val id = database.transactionDao().getByTransferGroupId("transfer-1").first().id
        database.transactionDao().delete(id)
        assertThat(database.transactionDao().getByTransferGroupId("transfer-1")).hasSize(2)
        assertFailsWith<IllegalArgumentException> {
            transactions.upsert(outgoing.copy(id = id, note = "Edited"))
        }
        transactions.delete(id)

        assertThat(database.transactionDao().getByTransferGroupId("transfer-1")).isEmpty()
        wallets.delete(1)
        assertThat(database.walletDao().getById(1)).isNull()
    }

    @Test
    fun failedSecondLegInsertionRollsBackTheFirstLeg() = runTest {
        seedWallets()
        val (outgoing, incoming) = transferPair()

        assertFailsWith<Exception> {
            transactions.upsertTransferPair(outgoing, incoming.copy(walletId = 999))
        }
        assertThat(database.transactionDao().getAll()).isEmpty()
    }

    @Test
    fun repositoryRejectsInvalidTransferAmount() = runTest {
        seedWallets()
        val (outgoing, incoming) = transferPair()

        assertFailsWith<IllegalArgumentException> {
            transactions.upsertTransferPair(
                outgoing.copy(amount = Money.ZERO),
                incoming.copy(amount = Money.ZERO),
            )
        }
        assertThat(database.transactionDao().getAll()).isEmpty()
    }

    @Test
    fun sameCurrencyTransferStillRejectsMismatchedAmounts() = runTest {
        seedWallets(wallet1Currency = "VND", wallet2Currency = "VND")
        val (outgoing, incoming) = transferPair()

        assertFailsWith<IllegalArgumentException> {
            transactions.upsertTransferPair(
                outgoing.copy(amount = Money(100_000L)),
                incoming.copy(amount = Money(200_000L)),
            )
        }
        assertThat(database.transactionDao().getAll()).isEmpty()
    }

    @Test
    fun crossCurrencyTransferAllowsDistinctPositiveAmountsOnInsertAndDelete() = runTest {
        seedWallets(wallet1Currency = "USD", wallet2Currency = "VND")
        val (baseOut, baseIn) = transferPair(groupId = "fx-transfer-1")
        val outgoing = baseOut.copy(amount = Money(1_000L)) // $10.00
        val incoming = baseIn.copy(amount = Money(25_000_000L)) // 250,000 VND

        val (outgoingId, incomingId) = transactions.upsertTransferPair(outgoing, incoming)

        assertThat(outgoingId).isGreaterThan(0L)
        assertThat(incomingId).isGreaterThan(0L)
        val stored = database.transactionDao().getByTransferGroupId("fx-transfer-1")
        assertThat(stored).hasSize(2)
        assertThat(stored.first { it.id == outgoingId }.amountCents).isEqualTo(1_000L)
        assertThat(stored.first { it.id == incomingId }.amountCents).isEqualTo(25_000_000L)

        transactions.delete(outgoingId)
        assertThat(database.transactionDao().getByTransferGroupId("fx-transfer-1")).isEmpty()
    }

    @Test
    fun linkAsInternalTransferPairLinksExistingAndCounterAtomically() = runTest {
        seedWallets()
        val existingId = transactions.upsert(
            Transaction(
                amount = Money(50_000_00L),
                type = TransactionType.EXPENSE,
                category = Category.OTHER,
                note = "Chuyen khoan",
                occurredAt = Instant.fromEpochMilliseconds(2_000),
                walletId = 1,
            ),
        )
        val counter = Transaction(
            amount = Money(50_000_00L),
            type = TransactionType.INCOME,
            category = Category.OTHER,
            note = "Nhan chuyen khoan",
            occurredAt = Instant.fromEpochMilliseconds(2_000),
            walletId = 2,
        )

        val result = transactions.linkAsInternalTransferPair(existingId, counter)

        assertThat(result.isSuccess).isTrue()
        val (linkedExistingId, counterId) = result.getOrThrow()
        assertThat(linkedExistingId).isEqualTo(existingId)
        assertThat(counterId).isGreaterThan(0L)

        val updatedExisting = database.transactionDao().getById(existingId)
        val savedCounter = database.transactionDao().getById(counterId)
        assertThat(updatedExisting?.isInternalTransfer).isTrue()
        assertThat(savedCounter?.isInternalTransfer).isTrue()
        assertThat(updatedExisting?.transferGroupId).isNotEmpty()
        assertThat(savedCounter?.transferGroupId).isEqualTo(updatedExisting?.transferGroupId)

        transactions.delete(counterId)
        assertThat(database.transactionDao().getAll()).isEmpty()
    }

    @Test
    fun linkAsInternalTransferPairRejectsInvalidInputsAndRollsBackAtomically() = runTest {
        seedWallets()
        val existingId = transactions.upsert(
            Transaction(
                amount = Money(50_000_00L),
                type = TransactionType.INCOME,
                category = Category.OTHER,
                note = "Nhan tien",
                occurredAt = Instant.fromEpochMilliseconds(3_000),
                walletId = 2,
            ),
        )

        // Same wallet rejected
        val sameWallet = transactions.linkAsInternalTransferPair(
            existingTxId = existingId,
            counterTransaction = Transaction(
                amount = Money(50_000_00L),
                type = TransactionType.EXPENSE,
                category = Category.OTHER,
                note = "Bad",
                occurredAt = Instant.fromEpochMilliseconds(3_000),
                walletId = 2,
            ),
        )
        assertThat(sameWallet.isFailure).isTrue()

        // Same type rejected
        val sameType = transactions.linkAsInternalTransferPair(
            existingTxId = existingId,
            counterTransaction = Transaction(
                amount = Money(50_000_00L),
                type = TransactionType.INCOME,
                category = Category.OTHER,
                note = "Bad",
                occurredAt = Instant.fromEpochMilliseconds(3_000),
                walletId = 1,
            ),
        )
        assertThat(sameType.isFailure).isTrue()

        // Foreign key violation on counter rolls back existing update
        val missingWallet = transactions.linkAsInternalTransferPair(
            existingTxId = existingId,
            counterTransaction = Transaction(
                amount = Money(50_000_00L),
                type = TransactionType.EXPENSE,
                category = Category.OTHER,
                note = "Bad FK",
                occurredAt = Instant.fromEpochMilliseconds(3_000),
                walletId = 999,
            ),
        )
        assertThat(missingWallet.isFailure).isTrue()

        val untouched = database.transactionDao().getById(existingId)
        assertThat(untouched?.isInternalTransfer).isFalse()
        assertThat(untouched?.transferGroupId).isNull()
        assertThat(database.transactionDao().getAll()).hasSize(1)
    }

    @Test
    fun unlinkedLegacyTransferCannotBeDeletedOrOrphanedByWalletDeletion() = runTest {
        seedWallets()
        val id = database.transactionDao().upsert(TransactionEntity(
            // Unlinked synthetic personal legacy transfer: known local owner, invalid pair.
            scopeKey = "LOCAL",
            amountCents = 12_345,
            type = "EXPENSE",
            category = "OTHER",
            note = "Old transfer",
            occurredAt = 1_000,
            walletId = 1,
            createdAt = 1_000,
            isInternalTransfer = true,
        ))

        assertFailsWith<IllegalArgumentException> { transactions.delete(id) }
        assertFailsWith<IllegalArgumentException> { wallets.delete(1) }
        assertThat(database.transactionDao().getById(id)).isNotNull()
    }
}
