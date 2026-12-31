package com.notepay.data.local

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.room.withTransaction
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import com.notepay.MainDispatcherRule
import com.notepay.ai.HybridNaturalTransactionParser
import com.notepay.ai.LegacyAiModelCleaner
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.navigation.Route
import com.notepay.data.datastore.AppSettingsDataStore
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import com.notepay.data.mapper.TransactionMapper
import com.notepay.data.mapper.WalletMapper
import com.notepay.data.repository.CategoryRepositoryImpl
import com.notepay.data.repository.TransactionRepositoryImpl
import com.notepay.data.repository.WalletRepositoryImpl
import com.notepay.data.sync.OwnedOutboxQueue
import com.notepay.domain.model.Category
import com.notepay.domain.model.SharedWalletRole
import com.notepay.domain.model.TransactionType
import com.notepay.domain.natural.NaturalParseResult
import com.notepay.domain.natural.NaturalParseSource
import com.notepay.domain.natural.NaturalTransactionDraft
import com.notepay.domain.repository.CategoryRepository
import com.notepay.domain.repository.SharedWalletRepository
import com.notepay.domain.repository.SubscriptionRepository
import com.notepay.domain.usecase.AddTransactionUseCase
import com.notepay.domain.usecase.DeleteTransactionUseCase
import com.notepay.domain.usecase.GetMonthlySummaryUseCase
import com.notepay.domain.usecase.SuggestCategoryUseCase
import com.notepay.feature.assets.shared.SharedWalletMembersViewModel
import com.notepay.feature.home.HomeViewModel
import com.notepay.feature.transaction.natural.NaturalEntryViewModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID
import kotlinx.coroutines.runBlocking

/**
 * Real Room and scoped repositories with synthetic fixtures; controlled
 * parser/provider and scheduler. No hosted member API or physical device claims.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@OptIn(ExperimentalCoroutinesApi::class)
class LedgerDeferredUiOriginRoomTest {
    @get:Rule val main = MainDispatcherRule(StandardTestDispatcher())
    private lateinit var context: Context
    private lateinit var database: NotePayDatabase
    private lateinit var authority: LedgerAuthority
    private lateinit var txRepo: TransactionRepositoryImpl
    private lateinit var walletRepo: WalletRepositoryImpl
    private lateinit var add: AddTransactionUseCase

    @Before
    fun setup() {
        context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, NotePayDatabase::class.java)
            .addCallback(NotePayDatabase.LEDGER_CONTROL_CREATE_CALLBACK).build()
        authority = LedgerAuthority(database, Dispatchers.IO)
        runBlocking {
            authority.open(authority.beginBoundary())
            database.walletDao().upsert(WalletEntity(
                id = 1L, name = "Synthetic local", initialBalanceCents = 0L,
                iconKey = "wallet", colorKey = "primary", createdAt = 1L, scopeKey = "LOCAL",
            ))
        }
        txRepo = TransactionRepositoryImpl(
            dao = ScopedTransactionAccess(database, authority, OwnedOutboxQueue(database, authority, Json)),
            mapper = TransactionMapper(), database = database, categoryRepository = CategoryRepositoryImpl(context),
            context = context, dispatcher = Dispatchers.IO,
        )
        walletRepo = WalletRepositoryImpl(
            access = ScopedWalletAccess(database, authority), mapper = WalletMapper(), dispatcher = Dispatchers.IO,
        )
        add = AddTransactionUseCase(txRepo, walletRepo, Dispatchers.IO)
    }

    @After
    fun teardown() = database.close()

    private suspend fun replaceLedgerWithSameWallet() {
        val prior = checkNotNull(authority.permit.value) { "fixture must begin with an admitted ledger" }
        val next = UUID.randomUUID().toString()
        authority.withRestoreExclusive {
            database.withTransaction {
                val marker = checkNotNull(database.ledgerControlDao().read())
                assertThat(marker.epoch).isEqualTo(prior.epoch)
                val operation = UUID.randomUUID().toString()
                database.transactionDao().deleteAll()
                database.openHelper.writableDatabase.execSQL("UPDATE wallets SET name='Synthetic replacement' WHERE id=1")
                check(database.ledgerControlDao().markLedgerCommitted(marker.epoch, next, operation, "synthetic-marker") == 1)
                check(database.ledgerControlDao().markSettingsApplied(next, operation) == 1)
                check(database.ledgerControlDao().complete(next, operation) == 1)
            }
        }
        val durable = checkNotNull(database.ledgerControlDao().read())
        assertThat(durable.epoch).isEqualTo(next)
        assertThat(durable.phase).isEqualTo("IDLE")
        val reopened = checkNotNull(authority.permit.value) { "committed replacement did not reopen LOCAL admission" }
        assertThat(reopened.epoch).isEqualTo(next)
        assertThat(reopened).isNotSameInstanceAs(prior)
        assertThat(reopened.accountScope).isNull()
        assertThat(walletRepo.getById(1L)?.name).isEqualTo("Synthetic replacement")
    }

    private suspend fun awaitNaturalWallets(vm: NaturalEntryViewModel) {
        // Room uses real IO; bound each positive readiness stage on a real clock.
        withContext(Dispatchers.IO) {
            withTimeout(10_000L) { vm.state.first { it.availableWallets.isNotEmpty() } }
        }
    }

    @Test
    fun adjustmentSheetClosesOnAuthorityBoundaryAndOldTargetCannotWriteButFreshCan() = runTest {
        val initial = requireNotNull(database.walletDao().getById(1L)).copy(walletType = "FUND", initialBalanceCents = 100L)
        database.walletDao().upsert(initial)
        val rates = mockk<com.notepay.data.remote.CurrencyRateRepository>()
        coEvery { rates.getVndRates() } returns com.notepay.data.remote.CurrencyRateSnapshot("VND", emptyMap(), "", 0L)
        val debtSummary = mockk<com.notepay.domain.usecase.debt.GetDebtSummaryUseCase>()
        every { debtSummary() } returns flowOf(com.notepay.domain.usecase.debt.DebtSummary(
            totalToCollect = com.notepay.domain.money.Money.ZERO,
            totalToPay = com.notepay.domain.money.Money.ZERO,
            netBalance = com.notepay.domain.money.Money.ZERO,
            activeDebtsCount = 0, overdueCount = 0, dueTodayCount = 0,
        ))
        fun viewModel() = com.notepay.feature.assets.main.AssetsViewModel(
            context = context, walletRepository = walletRepo, transactionRepository = txRepo,
            getDebtSummaryUseCase = debtSummary, transferBetweenWalletsUseCase = mockk(),
            currencyRateRepository = rates, ledgerAuthority = authority,
        )
        suspend fun item() = com.notepay.feature.assets.main.WalletAssetItem(
            wallet = requireNotNull(walletRepo.getById(1L)), balance = com.notepay.domain.money.Money(100L),
            monthlyIncome = com.notepay.domain.money.Money.ZERO, monthlyExpense = com.notepay.domain.money.Money.ZERO,
            transactionCount = 0,
        )
        val oldVm = viewModel()
        try {
            val target = oldVm.openAdjustBalance(item())
            withContext(Dispatchers.IO) {
                withTimeout(10_000L) { oldVm.state.first { it.adjustBalanceWallet === target } }
            }
            val actor = UUID.fromString("22222222-2222-4222-8222-222222222222")
            authority.open(authority.beginBoundary(), LedgerAuthority.VerifiedActor(actor, "synthetic-asset-b"))
            assertThat(oldVm.isAdjustmentOriginCurrent()).isFalse()
            withContext(Dispatchers.IO) {
                withTimeout(10_000L) { oldVm.state.first { it.adjustBalanceWallet == null } }
            }
            oldVm.submitAdjustBalance(target, 900L)
            assertThat(database.walletDao().getById(1L)).isEqualTo(initial)
            val fresh = viewModel()
            try {
                fresh.feedback.test {
                    val newTarget = fresh.openAdjustBalance(item())
                    fresh.submitAdjustBalance(newTarget, 250L)
                    assertThat(awaitItem().type).isEqualTo(FeedbackType.Success)
                }
                assertThat(database.walletDao().getById(1L)?.initialBalanceCents).isEqualTo(250L)
                assertThat(database.syncOutboxDao().getAll()).isEmpty()
            } finally {
                fresh.viewModelScope.cancel()
            }
        } finally {
            oldVm.viewModelScope.cancel()
        }
    }

    @Test
    fun renewalExpenseAndDueDateAreAtomicAndSameDueCannotBePaidTwice() = runTest {
        val repository = com.notepay.data.repository.SubscriptionRepositoryImpl(
            database.subscriptionDao(), com.notepay.data.mapper.SubscriptionMapper(), authority,
        )
        val id = repository.upsert(com.notepay.domain.model.Subscription(
            name = "Synthetic renewal", amount = com.notepay.domain.money.Money(5000L),
            category = "subscription", nextDueDate = kotlin.time.Instant.parse("2026-11-01T00:00:00Z"),
            repeatMonths = 1, remindDaysBefore = 3,
        ))
        val original = checkNotNull(repository.getById(id))
        val vm = com.notepay.feature.subscription.main.SubscriptionViewModel(
            subscriptionRepository = repository, transactionRepository = txRepo, context = context,
            addTransactionUseCase = add, walletRepository = walletRepo, ledgerAuthority = authority,
        )
        runBlocking {
            database.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER reject_renewal BEFORE UPDATE OF next_due_date ON subscriptions " +
                    "BEGIN SELECT RAISE(ABORT, 'synthetic renewal failure'); END",
            )
        }
        vm.feedback.test {
            vm.renewSubscription(original, recordExpense = true)
            assertThat(awaitItem().type).isEqualTo(FeedbackType.Error)
            assertThat(database.transactionDao().getAll()).isEmpty()
            assertThat(repository.getById(id)?.nextDueDate).isEqualTo(original.nextDueDate)
            runBlocking { database.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_renewal") }
            vm.renewSubscription(original, recordExpense = true)
            assertThat(awaitItem().type).isEqualTo(FeedbackType.Success)
            val newDue = repository.getById(id)?.nextDueDate
            assertThat(newDue).isNotEqualTo(original.nextDueDate)
            assertThat(database.transactionDao().getAll()).hasSize(1)
            vm.renewSubscription(original, recordExpense = true)
            assertThat(awaitItem().type).isEqualTo(FeedbackType.Error)
            assertThat(database.transactionDao().getAll()).hasSize(1)
            assertThat(repository.getById(id)?.nextDueDate).isEqualTo(newDue)
            cancelAndIgnoreRemainingEvents()
        }
        vm.viewModelScope.cancel()
    }

    @Test
    fun homeUndoAndOpenConfirmationCannotWriteIntoReplacementWithSameNumericIds() = runTest {
        val old = TransactionEntity(
            id = 42L, amountCents = 1000L, type = "EXPENSE", category = "OTHER",
            note = "Synthetic old", occurredAt = 10L, walletId = 1L, createdAt = 10L, scopeKey = "LOCAL",
        )
        database.transactionDao().upsert(old)
        val vm = HomeViewModel(
            walletRepo = walletRepo, transactionRepo = txRepo,
            deleteTransactionUseCase = DeleteTransactionUseCase(txRepo, Dispatchers.IO),
            getMonthlySummary = GetMonthlySummaryUseCase(txRepo),
            appSettingsDataStore = mockk<AppSettingsDataStore>(relaxed = true),
            subscriptionRepository = mockk<SubscriptionRepository>(relaxed = true),
            legacyModelCleaner = mockk<LegacyAiModelCleaner>(relaxed = true),
            context = context, addTransactionUseCase = add, ledgerAuthority = authority,
        )
        try {
            val origin = checkNotNull(authority.permit.value)
            val request = checkNotNull(vm.prepareDeleteTransaction(checkNotNull(txRepo.getById(42L)), origin))
            vm.feedback.test {
                vm.deleteTransaction(request)
                val deleted = awaitItem()
                assertThat(deleted.type).isEqualTo(FeedbackType.Success)
                assertThat(database.transactionDao().getAll()).isEmpty()
                replaceLedgerWithSameWallet()
                database.transactionDao().upsert(old.copy(note = "Synthetic replacement", amountCents = 9000L))
                checkNotNull(deleted.onAction).invoke()
                assertThat(awaitItem().type).isEqualTo(FeedbackType.Error)
                vm.deleteTransaction(request)
                assertThat(awaitItem().type).isEqualTo(FeedbackType.Error)
                assertThat(database.transactionDao().getAll().single().amountCents).isEqualTo(9000L)
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    private fun natural(handle: SavedStateHandle): NaturalEntryViewModel {
        val drafts = listOf(
            NaturalTransactionDraft("synthetic-one", 10L, TransactionType.EXPENSE, Category.OTHER, "one", LocalDate(2026,12,31), 1f),
            NaturalTransactionDraft("synthetic-two", 20L, TransactionType.EXPENSE, Category.OTHER, "two", LocalDate(2026,12,31), 1f),
        )
        val parser = mockk<HybridNaturalTransactionParser> {
            every { isAiConfiguredFlow } returns flowOf(false)
            every { parseOnDevice(any()) } returns NaturalParseResult(drafts, 1f, false, NaturalParseSource.ON_DEVICE)
        }
        val categories = mockk<CategoryRepository> {
            every { observeCategories() } returns flowOf(Category.getAll())
        }
        return NaturalEntryViewModel(
            addTransactionUseCase = add, walletRepository = walletRepo, categoryRepository = categories,
            suggestCategoryUseCase = mockk<SuggestCategoryUseCase>(relaxed = true),
            hybridNaturalParser = parser, context = context, ioDispatcher = main.testDispatcher,
            savedStateHandle = handle, ledgerAuthority = authority, transactionRepo = txRepo,
        )
    }

    @Test
    fun naturalSecondInsertFaultRollsBackWholeBatchAndExactSavedSubmissionRetryDoesNotDuplicate() = runTest {
        val handle = SavedStateHandle()
        val vm = natural(handle)
        var replay: NaturalEntryViewModel? = null
        var stale: NaturalEntryViewModel? = null
        try {
            awaitNaturalWallets(vm)
            vm.onInputChanged("synthetic two expenses")
            database.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER abort_natural BEFORE INSERT ON transactions WHEN NEW.note='two' " +
                    "BEGIN SELECT RAISE(ABORT,'synthetic fault'); END",
            )
            vm.feedback.test {
                vm.onSaveAllDrafts()
                assertThat(awaitItem().type).isEqualTo(FeedbackType.Error)
                assertThat(database.transactionDao().getAll()).isEmpty()
                cancelAndIgnoreRemainingEvents()
            }
            // Snapshot saved state before successful commit, as an interrupted
            // process may retain it. This is not a real force-stop.
            val saved = handle.keys().associateWith { handle.get<Any?>(it) }
            database.openHelper.writableDatabase.execSQL("DROP TRIGGER abort_natural")
            vm.feedback.test {
                vm.onSaveAllDrafts()
                assertThat(awaitItem().type).isEqualTo(FeedbackType.Success)
                cancelAndIgnoreRemainingEvents()
            }
            assertThat(database.transactionDao().getAll()).hasSize(2)
            val replayVm = natural(SavedStateHandle(saved))
            replay = replayVm
            awaitNaturalWallets(replayVm)
            replayVm.feedback.test {
                replayVm.onSaveAllDrafts()
                assertThat(awaitItem().type).isEqualTo(FeedbackType.Success)
                cancelAndIgnoreRemainingEvents()
            }
            assertThat(database.transactionDao().getAll()).hasSize(2)
            replaceLedgerWithSameWallet()
            val staleVm = natural(SavedStateHandle(saved))
            stale = staleVm
            // The replacement wallet with the reused numeric ID has already been proved visible via the
            // new permit. Do not require a stale draft to load/display the replacement's wallet list.
            assertThat(staleVm.state.value.drafts).hasSize(2)
            assertThat(staleVm.state.value.selectedWalletId).isEqualTo(1L)
            staleVm.feedback.test {
                staleVm.onSaveAllDrafts()
                val rejected = awaitItem()
                assertThat(rejected.type).isEqualTo(FeedbackType.Error)
                assertThat(rejected.message).isEqualTo(context.getString(com.notepay.R.string.ledger_action_stale))
                cancelAndIgnoreRemainingEvents()
            }
            assertThat(database.transactionDao().getAll()).isEmpty()
        } finally {
            vm.viewModelScope.cancel()
            replay?.viewModelScope?.cancel()
            stale?.viewModelScope?.cancel()
        }
    }

    @Test
    fun sharedMembersQueuedMutationCannotRebindFromAtoBWithSameWalletId() = runTest {
        val actorA = LedgerAuthority.VerifiedActor(UUID.randomUUID(), "synthetic-a")
        val actorB = LedgerAuthority.VerifiedActor(UUID.randomUUID(), "synthetic-b")
        authority.open(authority.beginBoundary(), actorA)
        database.walletDao().upsert(WalletEntity(
            id = 2L, name = "Synthetic shared A", initialBalanceCents = 0L, iconKey = "wallet",
            colorKey = "primary", createdAt = 1L, scopeKey = actorA.scopeKey,
            isShared = true, remoteId = "synthetic-remote-a", syncStatus = "SYNCED", sharedRole = "OWNER",
        ))
        database.walletDao().upsert(WalletEntity(
            id = 3L, name = "Synthetic shared B", initialBalanceCents = 0L, iconKey = "wallet",
            colorKey = "primary", createdAt = 1L, scopeKey = actorB.scopeKey,
            isShared = true, remoteId = "synthetic-remote-a", syncStatus = "SYNCED", sharedRole = "OWNER",
        ))
        val shared = mockk<SharedWalletRepository>(relaxed = true) {
            every { isCloudConfigured } returns true
            every { currentUserId() } answers { authority.permit.value?.actor?.subject?.toString() }
            coEvery { getMembers(any()) } returns Result.success(emptyList())
            coEvery { listInvites(any()) } returns Result.success(emptyList())
            coEvery { updateMember(any(), any(), any(), any()) } returns Result.success(Unit)
        }
        val vm = SharedWalletMembersViewModel(SavedStateHandle(mapOf(Route.SharedWalletMembers.ARG_WALLET_ID to 2L)), walletRepo, shared, context, authority)
        try {
            vm.state.first { it.wallet?.id == 2L && !it.isLoading }
            vm.updateMember("synthetic-member", SharedWalletRole.VIEWER, null)
            // Close admission before queued ViewModel coroutine is allowed to run.
            val next = authority.beginBoundary()
            authority.open(next, actorB)
            vm.state.first { it.wallet == null && it.members.isEmpty() }
            coVerify(exactly = 0) { shared.updateMember(any(), any(), any(), any()) }
        } finally {
            vm.viewModelScope.cancel()
        }
    }
}
