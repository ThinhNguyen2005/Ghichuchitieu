package com.notepay.data.repository

import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.entity.SyncOutboxEntity
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import com.notepay.data.mapper.TransactionMapper
import com.notepay.data.mapper.WalletMapper
import com.notepay.data.remote.supabase.SharedTransactionRemoteGateway
import com.notepay.data.remote.supabase.SupabaseClientProvider
import com.notepay.data.remote.supabase.dto.RemoteSharedTransactionDto
import com.notepay.data.sync.SharedWalletSyncCoordinator
import com.notepay.data.sync.SyncOutboxProcessor
import com.notepay.domain.model.AuthUser
import com.notepay.domain.model.Category
import com.notepay.domain.model.SharedWalletRole
import com.notepay.domain.model.SyncStatus
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.model.Wallet
import com.notepay.domain.money.Money
import com.notepay.domain.repository.AuthRepository
import com.notepay.domain.shared.SharedWalletPermissionDeniedException
import com.notepay.domain.usecase.AddTransactionUseCase
import com.notepay.domain.usecase.TransferBetweenWalletsUseCase
import io.github.jan.supabase.SupabaseClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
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
import java.math.BigDecimal
import kotlin.test.assertFailsWith
import kotlin.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class TransferAndAutoCaptureLedgerTest {

    private lateinit var database: NotePayDatabase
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
    private var currentUser: AuthUser? = AuthUser(uid = "uid-owner", displayName = "Owner")

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, NotePayDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        transactionRepository = TransactionRepositoryImpl(
            dao = database.transactionDao(),
            mapper = transactionMapper,
            database = database,
            categoryRepository = CategoryRepositoryImpl(context),
            context = context,
            dispatcher = Dispatchers.IO,
        )
        walletRepository = WalletRepositoryImpl(
            dao = database.walletDao(),
            transactionDao = database.transactionDao(),
            database = database,
            mapper = walletMapper,
            dispatcher = Dispatchers.IO,
        )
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
            override val currentUser: AuthUser? get() = this@TransferAndAutoCaptureLedgerTest.currentUser
            override suspend fun signInWithGoogle(idToken: String, rawNonce: String?): Result<AuthUser> =
                Result.failure(UnsupportedOperationException())
            override suspend fun signOut(): Result<Unit> = Result.success(Unit)
        }
        val supabaseProvider = object : SupabaseClientProvider(json) {
            override val isConfigured: Boolean = false
            override val client: SupabaseClient? = null
        }
        syncCoordinator = SharedWalletSyncCoordinator(
            context = context,
            outboxProcessor = outboxProcessor,
            transactionDao = database.transactionDao(),
            transactionMapper = transactionMapper,
            authRepository = authRepo,
            supabaseClientProvider = supabaseProvider,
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
    fun sharedTransferPair_rollsBackFirstLegAndOutboxWhenSecondLegFails() = runTest {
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

        assertFailsWith<IllegalStateException> {
            syncCoordinator.saveSharedTransferPair(sharedFrom, sharedTo) {
                val outgoingId = database.transactionDao().upsert(
                    TransactionEntity(
                        amountCents = 150_000_00L,
                        type = TransactionType.EXPENSE.name,
                        category = Category.OTHER.id,
                        note = "Transfer out",
                        occurredAt = fixedTimeMs,
                        walletId = sharedFrom.id,
                        createdAt = fixedTimeMs,
                        isInternalTransfer = true,
                        transferGroupId = "grp-rollback",
                        operationId = "op-out-rollback",
                        syncStatus = SyncStatus.PENDING.name,
                        updatedAtEpochMs = fixedTimeMs,
                    ),
                )
                syncCoordinator.enqueueSharedTransactionInTransaction(sharedFrom, outgoingId)
                error("Simulated failure before second transfer leg")
            }
        }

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

        // Same operationId targeting a different wallet skips dedup (walletId differs) and hits
        // TransactionDao.upsert (@Upsert). On Room 2.8.5, @Upsert swallows the UNIQUE conflict on
        // operation_id, runs UPDATE WHERE id = 0 (0 rows), leaves the existing row untouched, and
        // returns -1L. Documented as follow-up after PR #103 (Room 3.1+ native ON CONFLICT throws).
        val collisionId = transactionRepository.upsertPendingAutoCapture(
            sharedCapture.copy(walletId = personal.id, note = "Cross-wallet collision"),
        )
        assertThat(collisionId).isEqualTo(-1L)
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
    fun walletRepository_deleteSharedWallet_enforcesOwnerRoleAndTransferProtection() = runTest {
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

        assertFailsWith<SharedWalletPermissionDeniedException> { walletRepository.delete(viewerWallet.id) }
        assertFailsWith<SharedWalletPermissionDeniedException> { walletRepository.delete(editorWallet.id) }
        assertThat(walletRepository.getById(viewerWallet.id)).isNotNull()
        assertThat(walletRepository.getById(editorWallet.id)).isNotNull()

        transferUseCase(
            fromWalletId = ownerWallet.id,
            toWalletId = personalWallet.id,
            amount = Money(50_000_00L),
            outgoingNote = "Out",
            incomingNote = "In",
            occurredAt = Instant.fromEpochMilliseconds(fixedTimeMs),
        ).getOrThrow()

        assertFailsWith<IllegalArgumentException> { walletRepository.delete(ownerWallet.id) }
        val legId = database.transactionDao().observeByWallet(ownerWallet.id).first().single().id
        transactionRepository.delete(legId)

        walletRepository.delete(ownerWallet.id)
        assertThat(walletRepository.getById(ownerWallet.id)).isNull()
        assertThat(database.syncOutboxDao().getAll().map { it.action }).containsExactly(SyncOutboxEntity.ACTION_UPSERT)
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

    private object OfflineRemoteGateway : SharedTransactionRemoteGateway {
        override val isAvailable: Boolean = false
        override suspend fun upsertTransaction(payload: RemoteSharedTransactionDto): RemoteSharedTransactionDto =
            throw UnsupportedOperationException()
        override suspend fun fetchTransactions(walletRemoteId: String): List<RemoteSharedTransactionDto> = emptyList()
    }
}
