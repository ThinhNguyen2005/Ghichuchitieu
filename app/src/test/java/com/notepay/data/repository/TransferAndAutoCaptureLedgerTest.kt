package com.notepay.data.repository

import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.LedgerAuthority
import com.notepay.data.local.ScopedTransactionAccess
import com.notepay.data.local.ScopedWalletAccess
import kotlinx.coroutines.runBlocking
import com.notepay.data.local.entity.SyncOutboxEntity
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import com.notepay.data.mapper.TransactionMapper
import com.notepay.data.mapper.WalletMapper
import com.notepay.data.sync.SharedWalletSyncCoordinator
import com.notepay.domain.model.Category
import com.notepay.domain.model.SharedWalletRole
import com.notepay.domain.model.SyncStatus
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.model.Wallet
import com.notepay.domain.money.Money
import com.notepay.domain.model.SharedTransferUnsupportedException
import com.notepay.domain.usecase.AddTransactionUseCase
import com.notepay.domain.usecase.TransferBetweenWalletsUseCase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.math.BigDecimal
import kotlin.test.assertFailsWith
import kotlin.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class TransferAndAutoCaptureLedgerTest {

    private lateinit var database: NotePayDatabase
    private lateinit var authority: LedgerAuthority
    private lateinit var transactionRepository: TransactionRepositoryImpl
    private lateinit var walletRepository: WalletRepositoryImpl
    private lateinit var syncCoordinator: SharedWalletSyncCoordinator
    private lateinit var addTransactionUseCase: AddTransactionUseCase
    private lateinit var transferUseCase: TransferBetweenWalletsUseCase

    private val transactionMapper = TransactionMapper()
    private val walletMapper = WalletMapper()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }
    private var fixedTimeMs = 1_760_000_000_000L
    private val actorId = java.util.UUID.fromString("11111111-1111-4111-8111-111111111111")

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, NotePayDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(NotePayDatabase.LEDGER_CONTROL_CREATE_CALLBACK)
            .build()

        authority = LedgerAuthority(database, Dispatchers.IO)
        runBlocking { authority.open(authority.beginBoundary(),LedgerAuthority.VerifiedActor(actorId,"synthetic")) }
        transactionRepository = TransactionRepositoryImpl(
            dao = ScopedTransactionAccess(database, authority, com.notepay.data.sync.OwnedOutboxQueue(database, authority, kotlinx.serialization.json.Json)),
            mapper = transactionMapper,
            database = database,
            categoryRepository = CategoryRepositoryImpl(context),
            context = context,
            dispatcher = Dispatchers.IO,
        )
        walletRepository = WalletRepositoryImpl(
            access = ScopedWalletAccess(database, authority),
            mapper = walletMapper,
            dispatcher = Dispatchers.IO,
        )
        syncCoordinator = SharedWalletSyncCoordinator(
            context = context,
            authority = authority,
            queue = com.notepay.data.sync.OwnedOutboxQueue(database,authority,json),
            transactionMapper = transactionMapper,
            database = database,
        )
        addTransactionUseCase = AddTransactionUseCase(
            transactionRepo = transactionRepository,
            walletRepo = walletRepository,
            dispatcher = Dispatchers.IO,
            budgetAlertNotifier = null,
            sharedWalletCoordinator = syncCoordinator,
        )
        transferUseCase = TransferBetweenWalletsUseCase(
            transactionRepository = transactionRepository,
            walletRepository = walletRepository,
            sharedTransactionSyncPort = syncCoordinator,
            ioDispatcher = Dispatchers.IO,
        )
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun sameCurrencyTransfer_keepsExactBalancesAndExcludesTransferFromMonthlyStats() = runTest {
        val w1 = seedWallet(id = 1L, name = "Bank", initialBalanceCents = 100_000_000L, currencyCode = "VND")
        val w2 = seedWallet(id = 2L, name = "Cash", initialBalanceCents = 20_000_000L, currencyCode = "VND")
        val occurredAt = Instant.fromEpochMilliseconds(fixedTimeMs)
        val monthStart = fixedTimeMs - 10_000L
        val monthEnd = fixedTimeMs + 10_000L

        addTransactionUseCase(
            sampleTx(walletId = w1.id, amountCents = 5_000_000L, type = TransactionType.EXPENSE, note = "Lunch", occurredAt = occurredAt),
        ).getOrThrow()
        addTransactionUseCase(
            sampleTx(walletId = w2.id, amountCents = 10_000_000L, type = TransactionType.INCOME, note = "Refund", occurredAt = occurredAt),
        ).getOrThrow()

        transferUseCase(
            fromWalletId = w1.id,
            toWalletId = w2.id,
            amount = Money(30_000_000L),
            outgoingNote = "Bank -> Cash",
            incomingNote = "Cash <- Bank",
            occurredAt = occurredAt,
        ).getOrThrow()

        val allTx = database.transactionDao().getAll()
        val transferLegs = allTx.filter { it.isInternalTransfer }
        assertThat(transferLegs).hasSize(2)
        assertThat(transferLegs.map { it.transferGroupId }.toSet()).hasSize(1)
        assertThat(transferLegs.first { it.walletId == w1.id }.type).isEqualTo(TransactionType.EXPENSE.name)
        assertThat(transferLegs.first { it.walletId == w2.id }.type).isEqualTo(TransactionType.INCOME.name)
        assertThat(transferLegs.map { it.amountCents }).containsExactly(30_000_000L, 30_000_000L)

        val stats = transactionRepository.observeWalletStats(monthStart, monthEnd).first().associateBy { it.walletId }
        val w1Stats = stats.getValue(w1.id)
        val w2Stats = stats.getValue(w2.id)
        assertThat(w1.initialBalance + w1Stats.allTimeIncome - w1Stats.allTimeExpense).isEqualTo(Money(65_000_000L))
        assertThat(w2.initialBalance + w2Stats.allTimeIncome - w2Stats.allTimeExpense).isEqualTo(Money(60_000_000L))
        assertThat(w1Stats.currentMonthExpense).isEqualTo(Money(5_000_000L))
        assertThat(w1Stats.currentMonthIncome).isEqualTo(Money.ZERO)
        assertThat(w2Stats.currentMonthIncome).isEqualTo(Money(10_000_000L))
        assertThat(w2Stats.currentMonthExpense).isEqualTo(Money.ZERO)
        assertThat(w1Stats.txCount).isEqualTo(2)
        assertThat(w2Stats.txCount).isEqualTo(2)

        val nonTransfers = transactionRepository.observeRecentNonTransfers(0L).first()
        assertThat(nonTransfers.map { it.note }).containsExactly("Lunch", "Refund")

        // Delete using the incoming leg and confirm both legs and balances recover cleanly.
        val incomingLegId = transferLegs.first { it.walletId == w2.id }.id
        transactionRepository.delete(incomingLegId)

        val afterDelete = transactionRepository.observeWalletStats(monthStart, monthEnd).first().associateBy { it.walletId }
        assertThat(w1.initialBalance + afterDelete.getValue(w1.id).allTimeIncome - afterDelete.getValue(w1.id).allTimeExpense)
            .isEqualTo(Money(95_000_000L))
        assertThat(w2.initialBalance + afterDelete.getValue(w2.id).allTimeIncome - afterDelete.getValue(w2.id).allTimeExpense)
            .isEqualTo(Money(30_000_000L))
        assertThat(afterDelete.getValue(w1.id).txCount).isEqualTo(1)
        assertThat(afterDelete.getValue(w2.id).txCount).isEqualTo(1)
    }

    @Test
    fun crossCurrencyTransfer_preservesDistinctAmountsCurrenciesStatsAndRestoresOnDelete() = runTest {
        val usdWallet = seedWallet(id = 1L, name = "USD", initialBalanceCents = 10_000L, currencyCode = "USD")
        val vndWallet = seedWallet(id = 2L, name = "VND", initialBalanceCents = 10_000_000L, currencyCode = "VND")
        val occurredAt = Instant.fromEpochMilliseconds(fixedTimeMs)
        val monthStart = fixedTimeMs - 10_000L
        val monthEnd = fixedTimeMs + 10_000L

        transferUseCase(
            fromWalletId = usdWallet.id,
            toWalletId = vndWallet.id,
            amount = Money(1_000L), // $10.00
            outgoingNote = "USD -> VND",
            incomingNote = "VND <- USD",
            occurredAt = occurredAt,
            rates = mapOf("USD" to BigDecimal("0.00004")), // 1 USD = 25,000 VND
        ).getOrThrow()

        val stored = database.transactionDao().getAll()
        assertThat(stored).hasSize(2)
        val outgoingLeg = stored.first { it.walletId == usdWallet.id }
        val incomingLeg = stored.first { it.walletId == vndWallet.id }
        assertThat(outgoingLeg.amountCents).isEqualTo(1_000L)
        assertThat(incomingLeg.amountCents).isEqualTo(25_000_000L)
        assertThat(outgoingLeg.transferGroupId).isEqualTo(incomingLeg.transferGroupId)
        assertThat(database.walletDao().getById(usdWallet.id)?.currencyCode).isEqualTo("USD")
        assertThat(database.walletDao().getById(vndWallet.id)?.currencyCode).isEqualTo("VND")

        val stats = transactionRepository.observeWalletStats(monthStart, monthEnd).first().associateBy { it.walletId }
        val usdStats = stats.getValue(usdWallet.id)
        val vndStats = stats.getValue(vndWallet.id)
        assertThat(usdWallet.initialBalance + usdStats.allTimeIncome - usdStats.allTimeExpense).isEqualTo(Money(9_000L))
        assertThat(vndWallet.initialBalance + vndStats.allTimeIncome - vndStats.allTimeExpense).isEqualTo(Money(35_000_000L))
        assertThat(usdStats.currentMonthIncome).isEqualTo(Money.ZERO)
        assertThat(usdStats.currentMonthExpense).isEqualTo(Money.ZERO)
        assertThat(vndStats.currentMonthIncome).isEqualTo(Money.ZERO)
        assertThat(vndStats.currentMonthExpense).isEqualTo(Money.ZERO)

        transactionRepository.delete(outgoingLeg.id)

        assertThat(database.transactionDao().getAll()).isEmpty()
        assertThat(transactionRepository.observeWalletStats(monthStart, monthEnd).first()).isEmpty()
        assertThat(database.walletDao().getById(usdWallet.id)?.initialBalanceCents).isEqualTo(10_000L)
        assertThat(database.walletDao().getById(vndWallet.id)?.initialBalanceCents).isEqualTo(10_000_000L)
    }

    @Test
    fun sharedTransferPair_refusesBeforeFirstLegAndOutbox() = runTest {
        val sharedFrom = seedWallet(
            id = 1L,
            name = "Shared Source",
            initialBalanceCents = 0L,
            currencyCode = "VND",
            isShared = true,
            remoteId = "remote-src",
            role = SharedWalletRole.OWNER,
        )
        val sharedTo = seedWallet(
            id = 2L,
            name = "Shared Target",
            initialBalanceCents = 0L,
            currencyCode = "VND",
            isShared = true,
            remoteId = "remote-dst",
            role = SharedWalletRole.EDITOR,
        )

        var invoked = false
        assertFailsWith<SharedTransferUnsupportedException> {
            syncCoordinator.saveSharedTransferPair(sharedFrom, sharedTo) {
                invoked = true
                error("Shared transfer must reject before callback")
            }
        }
        assertThat(invoked).isFalse()
        assertThat(database.transactionDao().getAll()).isEmpty()
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
    }

    @Test
    fun duplicateTransferGroupId_isRejectedWithoutOverwritingExistingPair() = runTest {
        val w1 = seedWallet(id = 1L, name = "W1", initialBalanceCents = 0L, currencyCode = "VND")
        val w2 = seedWallet(id = 2L, name = "W2", initialBalanceCents = 0L, currencyCode = "VND")
        val occurredAt = Instant.fromEpochMilliseconds(fixedTimeMs)

        val outgoing = sampleTx(w1.id, 100_000_00L, TransactionType.EXPENSE, "First out", occurredAt)
            .copy(isInternalTransfer = true, transferGroupId = "dup-group")
        val incoming = sampleTx(w2.id, 100_000_00L, TransactionType.INCOME, "First in", occurredAt)
            .copy(isInternalTransfer = true, transferGroupId = "dup-group")
        transactionRepository.upsertTransferPair(outgoing, incoming)

        assertFailsWith<IllegalArgumentException> {
            transactionRepository.upsertTransferPair(
                outgoing.copy(amount = Money(999_000_00L), note = "Duplicate out"),
                incoming.copy(amount = Money(999_000_00L), note = "Duplicate in"),
            )
        }

        val rows = database.transactionDao().getByTransferGroupId("dup-group")
        assertThat(rows).hasSize(2)
        assertThat(rows.map { it.amountCents }).containsExactly(100_000_00L, 100_000_00L)
    }

    @Test
    fun autoCapture_duplicateOperationId_isIdempotentOnPersonalAndSharedWallets() = runTest {
        val personal = seedWallet(id = 1L, name = "Personal", initialBalanceCents = 0L, currencyCode = "VND")
        val shared = seedWallet(
            id = 2L,
            name = "Shared",
            initialBalanceCents = 0L,
            currencyCode = "VND",
            isShared = true,
            remoteId = "remote-shared-ac",
            role = SharedWalletRole.OWNER,
        )
        val occurredAt = Instant.fromEpochMilliseconds(fixedTimeMs)

        val personalCapture = sampleTx(
            walletId = personal.id,
            amountCents = 42_000_00L,
            type = TransactionType.EXPENSE,
            note = "Bank SMS debit",
            occurredAt = occurredAt,
        ).copy(isAutoCapture = true, operationId = "notif-personal-001")
        val firstPersonalId = addTransactionUseCase.addPendingAutoCapture(personalCapture).getOrThrow()
        val secondPersonalId = addTransactionUseCase.addPendingAutoCapture(personalCapture).getOrThrow()

        assertThat(secondPersonalId).isEqualTo(firstPersonalId)
        assertThat(database.transactionDao().observeByWallet(personal.id).first()).hasSize(1)

        val sharedCapture = sampleTx(
            walletId = shared.id,
            amountCents = 75_000_00L,
            type = TransactionType.EXPENSE,
            note = "Shared card alert",
            occurredAt = occurredAt,
        ).copy(isAutoCapture = true, operationId = "notif-shared-002")
        val firstSharedId = addTransactionUseCase.addPendingAutoCapture(sharedCapture).getOrThrow()
        val secondSharedId = addTransactionUseCase.addPendingAutoCapture(sharedCapture).getOrThrow()

        assertThat(secondSharedId).isEqualTo(firstSharedId)
        assertThat(database.transactionDao().observeByWallet(shared.id).first()).hasSize(1)
        assertThat(database.syncOutboxDao().getAll().filter { it.operationId == "notif-shared-002" }).hasSize(1)

        val directRetryId = transactionRepository.upsertPendingAutoCapture(sharedCapture)
        assertThat(directRetryId).isEqualTo(firstSharedId)

        // Scoped uniqueness must not allow a visible shared receipt to be replayed into LOCAL.
        val rowsBefore = database.transactionDao().getAll()
        val outboxBefore = database.syncOutboxDao().getAll()
        val collision = sharedCapture.copy(walletId = personal.id, note = "Cross-wallet collision")
        assertFailsWith<IllegalArgumentException> {
            transactionRepository.upsertPendingAutoCapture(collision)
        }
        assertThat(addTransactionUseCase.addPendingAutoCapture(collision).isFailure).isTrue()
        val reverseCollision = personalCapture.copy(walletId = shared.id, note = "Reverse collision")
        assertThat(addTransactionUseCase.addPendingAutoCapture(reverseCollision).isFailure).isTrue()
        assertThat(database.transactionDao().getAll()).containsExactlyElementsIn(rowsBefore)
        assertThat(database.syncOutboxDao().getAll()).containsExactlyElementsIn(outboxBefore)
        assertThat(database.transactionDao().getById(firstSharedId)?.walletId).isEqualTo(shared.id)
        assertThat(database.transactionDao().getById(firstSharedId)?.note).isEqualTo("Shared card alert")
        assertThat(database.transactionDao().getAll()).hasSize(2)
        val stats = transactionRepository.observeWalletStats(fixedTimeMs - 1_000L, fixedTimeMs + 1_000L)
            .first()
            .associateBy { it.walletId }
        assertThat(stats.getValue(personal.id).allTimeExpense).isEqualTo(Money(42_000_00L))
        assertThat(stats.getValue(personal.id).txCount).isEqualTo(1)
        assertThat(stats.getValue(shared.id).allTimeExpense).isEqualTo(Money(75_000_00L))
        assertThat(stats.getValue(shared.id).txCount).isEqualTo(1)
    }

    @Test
    fun pendingCaptureProviderIdentityRejectsHiddenCollisionAndFreshActorOperationSucceeds() = runTest {
        val a = requireNotNull(authority.permit.value)
        val operationA = "aaaaaaaa-1111-4111-8111-aaaaaaaaaaaa"
        val operationB = "bbbbbbbb-2222-4222-8222-bbbbbbbbbbbb"
        val walletA = seedWallet(10L, "Actor A", 0L, "VND", true, "remote-a", SharedWalletRole.OWNER)
        val capture = sampleTx(10L, 42_000L, TransactionType.EXPENSE, "Synthetic A", Instant.fromEpochMilliseconds(fixedTimeMs))
            .copy(isAutoCapture = true, operationId = operationA)
        val preparedA = syncCoordinator.prepareTransactionForUpsert(walletA, capture, existing = null)
        val idA = authority.withOrigin(a) { transactionRepository.upsertPendingAutoCapture(preparedA) }
        val rowA = requireNotNull(database.transactionDao().getById(idA))
        val outboxA = database.syncOutboxDao().getAll().single()

        val actorB = LedgerAuthority.VerifiedActor(
            java.util.UUID.fromString("22222222-2222-4222-8222-222222222222"), "synthetic-b",
        )
        val b = authority.open(authority.beginBoundary(), actorB)
        val walletB = seedWallet(20L, "Actor B", 0L, "VND", true, "remote-b", SharedWalletRole.OWNER)
        val local = seedWallet(30L, "Local", 0L, "VND")
        assertThat(transactionRepository.getByOperationId(operationA)).isNull()
        assertThat(transactionRepository.getById(idA)).isNull()
        assertFailsWith<com.notepay.domain.model.StaleLedgerDraftException> {
            authority.withOrigin(a) { transactionRepository.upsertPendingAutoCapture(preparedA) }
        }

        val collision = syncCoordinator.prepareTransactionForUpsert(
            walletB, capture.copy(walletId = walletB.id, note = "Synthetic B collision"), existing = null,
        )
        val unavailable = assertFailsWith<com.notepay.domain.model.OperationIdentifierUnavailableException> {
            authority.withOrigin(b) { transactionRepository.upsertPendingAutoCapture(collision) }
        }
        assertThat(unavailable.message).isEqualTo("Operation identifier unavailable")
        assertFailsWith<com.notepay.domain.model.OperationIdentifierUnavailableException> {
            authority.withOrigin(b) { transactionRepository.upsertPendingAutoCapture(capture.copy(walletId = local.id)) }
        }
        assertThat(transactionRepository.getByOperationId(operationA)).isNull()
        assertThat(database.transactionDao().getAll()).containsExactly(rowA)
        assertThat(database.syncOutboxDao().getAll()).containsExactly(outboxA)

        // Provider identity is globally unique; a genuinely new B capture has its own UUID.
        val preparedB = syncCoordinator.prepareTransactionForUpsert(
            walletB, capture.copy(walletId = walletB.id, operationId = operationB, note = "Synthetic B"), existing = null,
        )
        val idB = authority.withOrigin(b) { transactionRepository.upsertPendingAutoCapture(preparedB) }
        val retryB = authority.withOrigin(b) { transactionRepository.upsertPendingAutoCapture(preparedB) }
        assertThat(retryB).isEqualTo(idB)
        assertThat(idB).isNotEqualTo(idA)
        assertThat(transactionRepository.getByOperationId(operationB)?.id).isEqualTo(idB)
        assertThat(transactionRepository.getByOperationId(operationA)).isNull()
        val rowB = requireNotNull(database.transactionDao().getById(idB))
        assertThat(rowB.scopeKey).isEqualTo(actorB.scopeKey)
        assertThat(database.transactionDao().getById(idA)).isEqualTo(rowA)
        assertThat(database.syncOutboxDao().getAll()).hasSize(2)
        assertThat(database.syncOutboxDao().getAll().first { it.operationId == operationA }).isEqualTo(outboxA)

        authority.open(authority.beginBoundary(), requireNotNull(a.actor))
        assertThat(transactionRepository.getByOperationId(operationA)?.id).isEqualTo(idA)
        assertThat(transactionRepository.getByOperationId(operationB)).isNull()
        assertThat(transactionRepository.getById(idB)).isNull()
        assertThat(database.transactionDao().getAll()).containsExactly(rowA, rowB)
    }

    @Test
    fun walletRepository_refusesLocalDeletionAndMixedTransferOfAllSharedRoles() = runTest {
        val viewerWallet = seedWallet(
            id = 10L,
            name = "Viewer Shared",
            initialBalanceCents = 0L,
            currencyCode = "VND",
            isShared = true,
            remoteId = "remote-viewer",
            role = SharedWalletRole.VIEWER,
        )
        val editorWallet = seedWallet(
            id = 11L,
            name = "Editor Shared",
            initialBalanceCents = 0L,
            currencyCode = "VND",
            isShared = true,
            remoteId = "remote-editor",
            role = SharedWalletRole.EDITOR,
        )
        val ownerWallet = seedWallet(
            id = 12L,
            name = "Owner Shared",
            initialBalanceCents = 0L,
            currencyCode = "VND",
            isShared = true,
            remoteId = "remote-owner",
            role = SharedWalletRole.OWNER,
        )
        val personalWallet = seedWallet(id = 13L, name = "Personal", initialBalanceCents = 0L, currencyCode = "VND")

        assertFailsWith<IllegalStateException> { walletRepository.delete(viewerWallet.id) }
        assertFailsWith<IllegalStateException> { walletRepository.delete(editorWallet.id) }
        assertFailsWith<IllegalStateException> { walletRepository.delete(ownerWallet.id) }
        assertThat(walletRepository.getById(viewerWallet.id)).isNotNull()
        assertThat(walletRepository.getById(editorWallet.id)).isNotNull()
        assertThat(walletRepository.getById(ownerWallet.id)).isNotNull()

        assertFailsWith<SharedTransferUnsupportedException> {
            transferUseCase(
                fromWalletId = ownerWallet.id, toWalletId = personalWallet.id,
                amount = Money(50_000_00L), outgoingNote = "Out", incomingNote = "In",
                occurredAt = Instant.fromEpochMilliseconds(fixedTimeMs),
            ).getOrThrow()
        }
        assertThat(database.transactionDao().getAll()).isEmpty()
        assertThat(database.syncOutboxDao().getAll()).isEmpty()
    }

    private suspend fun seedWallet(
        id: Long,
        name: String,
        initialBalanceCents: Long,
        currencyCode: String,
        isShared: Boolean = false,
        remoteId: String? = null,
        role: SharedWalletRole? = null,
    ): Wallet {
        val entity = WalletEntity(
            scopeKey = if (isShared) requireNotNull(authority.permit.value?.accountScope) else "LOCAL",
            id = id,
            name = name,
            initialBalanceCents = initialBalanceCents,
            iconKey = Wallet.ICON_BANK,
            colorKey = Wallet.COLOR_PRIMARY,
            createdAt = fixedTimeMs,
            currencyCode = currencyCode,
            purpose = if (isShared) "SHARED" else "PERSONAL",
            remoteId = remoteId,
            isShared = isShared,
            syncStatus = if (isShared) SyncStatus.SYNCED.name else SyncStatus.LOCAL_ONLY.name,
            sharedRole = role?.name,
            updatedAtEpochMs = fixedTimeMs,
        )
        database.walletDao().upsert(entity)
        return walletMapper.toDomain(requireNotNull(database.walletDao().getById(id)))
    }

    private fun sampleTx(
        walletId: Long,
        amountCents: Long,
        type: TransactionType,
        note: String,
        occurredAt: Instant,
    ): Transaction = Transaction(
        amount = Money(amountCents),
        type = type,
        category = if (type == TransactionType.INCOME) Category.INCOME_OTHER else Category.FOOD,
        note = note,
        occurredAt = occurredAt,
        walletId = walletId,
        createdAt = occurredAt,
    )

}
