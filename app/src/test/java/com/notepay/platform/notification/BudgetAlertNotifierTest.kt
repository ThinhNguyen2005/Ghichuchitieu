package com.notepay.platform.notification

import android.content.Context
import com.notepay.core.platform.notification.BudgetAlertNotifier
import com.notepay.core.platform.notification.NotificationHelper
import com.notepay.data.datastore.AppSettingsDataStore
import com.notepay.data.datastore.BudgetSettings
import com.notepay.data.datastore.BudgetSettingsStore
import com.notepay.data.remote.CurrencyRateRepository
import com.notepay.data.remote.CurrencyRateSnapshot
import com.notepay.domain.TestData
import com.notepay.domain.model.TransactionType
import com.notepay.domain.money.Money
import com.notepay.domain.repository.TransactionRepository
import com.notepay.domain.repository.WalletRepository
import com.notepay.domain.usecase.GetMonthlySummaryUseCase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.TimeZone
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.math.BigDecimal
import kotlin.time.Clock
import kotlin.time.Instant

class BudgetAlertNotifierTest {

    private val fixedInstant = Instant.parse("2026-09-15T10:00:00Z")
    private val fixedMonthKey = "2026-09"
    private val fixedClock = object : Clock {
        override fun now(): Instant = fixedInstant
    }

    private val appSettingsDataStore = mockk<AppSettingsDataStore>(relaxed = true)
    private val budgetSettingsStore = mockk<BudgetSettingsStore>(relaxed = true)
    private val walletRepository = mockk<WalletRepository>(relaxed = true)
    private val getMonthlySummaryUseCase = mockk<GetMonthlySummaryUseCase>()
    private val transactionRepository = mockk<TransactionRepository>(relaxed = true)
    private val currencyRateRepository = mockk<CurrencyRateRepository>(relaxed = true)
    private val context = mockk<Context>(relaxed = true)

    private val notifier = BudgetAlertNotifier(
        appSettingsDataStore = appSettingsDataStore,
        budgetSettingsStore = budgetSettingsStore,
        walletRepository = walletRepository,
        getMonthlySummaryUseCase = getMonthlySummaryUseCase,
        context = context,
        transactionRepository = transactionRepository,
        currencyRateRepository = currencyRateRepository,
        clock = fixedClock,
        timeZone = TimeZone.UTC,
    )

    @Before
    fun setUp() {
        mockkObject(NotificationHelper)
        every { NotificationHelper.sendBudgetAlert(any(), any(), any(), any(), any()) } returns true
        coEvery { budgetSettingsStore.settings } returns flowOf(BudgetSettings())
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `checkAndNotify when disabled does not query budget or notify`() = runTest {
        coEvery { appSettingsDataStore.budgetAlertsEnabled } returns flowOf(false)

        notifier.checkAndNotify(1L)

        coVerify(exactly = 0) { walletRepository.getById(any()) }
        coVerify(exactly = 0) { NotificationHelper.sendBudgetAlert(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `checkAndNotify when spending reaches 80 percent sends warning notification and records 80`() = runTest {
        coEvery { appSettingsDataStore.budgetAlertsEnabled } returns flowOf(true)
        coEvery { appSettingsDataStore.getBudgetAlertThreshold("wallet_1", fixedMonthKey) } returns 0

        val wallet = TestData.wallet(id = 1L, name = "Chính").copy(
            budgetLimit = Money(10_000_000L),
        )
        coEvery { walletRepository.getById(1L) } returns wallet
        every { getMonthlySummaryUseCase.invoke(2026, 9, 1L) } returns flowOf(summaryOf(8_500_000L))

        notifier.checkAndNotify(1L)

        coVerify(exactly = 1) {
            NotificationHelper.sendBudgetAlert(
                context = any(),
                isOverspent = false,
                spentFormatted = any(),
                limitFormatted = any(),
                percentage = 85,
            )
        }
        coVerify(exactly = 1) {
            appSettingsDataStore.recordBudgetAlertNotification("wallet_1", fixedMonthKey, 80)
        }
    }

    @Test
    fun `denied delivery never consumes threshold and later granted delivery may retry`() = runTest {
        coEvery { appSettingsDataStore.budgetAlertsEnabled } returns flowOf(true)
        coEvery { appSettingsDataStore.getBudgetAlertThreshold("wallet_1", fixedMonthKey) } returns 0
        coEvery { walletRepository.getById(1L) } returns TestData.wallet(id = 1L).copy(
            budgetLimit = Money(10_000_000L),
        )
        every { getMonthlySummaryUseCase.invoke(2026, 9, 1L) } returns flowOf(summaryOf(8_500_000L))
        every { NotificationHelper.sendBudgetAlert(any(), any(), any(), any(), any()) } returnsMany listOf(false, true)

        notifier.checkAndNotify(1L)
        coVerify(exactly = 0) { appSettingsDataStore.recordBudgetAlertNotification(any(), any(), any()) }
        notifier.checkAndNotify(1L)
        coVerify(exactly = 2) { NotificationHelper.sendBudgetAlert(any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { appSettingsDataStore.recordBudgetAlertNotification("wallet_1", fixedMonthKey, 80) }
    }

    @Test
    fun `durable epoch preserves notification receipt over new permit but never reuses restored wallet receipt`() = runTest {
        val ledger = mockk<com.notepay.data.local.LocalWidgetLedger>()
        fun newPermit(epoch: String) = com.notepay.data.local.LedgerAuthority.Permit(
            com.notepay.data.local.LedgerAuthority.Boundary(), epoch, null,
        )
        var current = newPermit("durable-epoch-a")
        every { ledger.currentPermit() } answers { current }
        val wallet = TestData.wallet(id = 1L, budgetLimit = Money(10_000_000L))
        val transaction = TestData.transaction(id = 1L, walletId = 1L, amount = Money(8_500_000L), occurredAt = fixedInstant)
        coEvery { ledger.read(any(), any(), any()) } returns com.notepay.data.local.LocalWidgetLedger.Snapshot(
            listOf(wallet), listOf(transaction), listOf(fixedInstant),
        )
        val receipts = mutableMapOf<Pair<String, String>, Int>()
        coEvery { appSettingsDataStore.getBudgetAlertThreshold(any(), any()) } coAnswers {
            receipts[firstArg<String>() to secondArg<String>()] ?: 0
        }
        coEvery { appSettingsDataStore.recordBudgetAlertNotification(any(), any(), any()) } coAnswers {
            receipts[firstArg<String>() to secondArg<String>()] = thirdArg<Int>()
        }
        coEvery { appSettingsDataStore.budgetAlertsEnabled } returns flowOf(true)
        val scopedNotifier = BudgetAlertNotifier(
            appSettingsDataStore, budgetSettingsStore, walletRepository, getMonthlySummaryUseCase,
            context, transactionRepository, currencyRateRepository, fixedClock, TimeZone.UTC, ledger,
        )
        scopedNotifier.checkAndNotify(1L)
        current = newPermit("durable-epoch-a")
        scopedNotifier.checkAndNotify(1L)
        coVerify(exactly = 1) { NotificationHelper.sendBudgetAlert(any(), any(), any(), any(), any()) }
        current = newPermit("durable-epoch-b")
        scopedNotifier.checkAndNotify(1L)
        coVerify(exactly = 2) { NotificationHelper.sendBudgetAlert(any(), any(), any(), any(), any()) }
        kotlin.test.assertEquals(
            mapOf(
                ("ledger:durable-epoch-a:wallet_1" to fixedMonthKey) to 80,
                ("ledger:durable-epoch-b:wallet_1" to fixedMonthKey) to 80,
            ),
            receipts,
        )
    }

    @Test
    fun `exact long budget boundaries do not notify one minor unit early`() = runTest {
        val limit = 1_000_000_000_000_000_000L
        coEvery { appSettingsDataStore.budgetAlertsEnabled } returns flowOf(true)
        coEvery { walletRepository.getById(1L) } returns TestData.wallet(id = 1L, budgetLimit = Money(limit))
        coEvery { appSettingsDataStore.getBudgetAlertThreshold("wallet_1", fixedMonthKey) } returns 0
        every { getMonthlySummaryUseCase.invoke(2026, 9, 1L) } returnsMany listOf(
            flowOf(summaryOf(799_999_999_999_999_999L)), flowOf(summaryOf(800_000_000_000_000_000L)),
            flowOf(summaryOf(limit - 1)), flowOf(summaryOf(limit)),
        )
        notifier.checkAndNotify(1L)
        coVerify(exactly = 0) { NotificationHelper.sendBudgetAlert(any(), any(), any(), any(), any()) }
        notifier.checkAndNotify(1L)
        coVerify(exactly = 1) { NotificationHelper.sendBudgetAlert(any(), false, any(), any(), 80) }
        coEvery { appSettingsDataStore.getBudgetAlertThreshold("wallet_1", fixedMonthKey) } returns 80
        notifier.checkAndNotify(1L)
        coVerify(exactly = 0) { NotificationHelper.sendBudgetAlert(any(), true, any(), any(), any()) }
        notifier.checkAndNotify(1L)
        coVerify(exactly = 1) { NotificationHelper.sendBudgetAlert(any(), true, any(), any(), 100) }
    }

    @Test
    fun `checkAndNotify when spending reaches 100 percent sends exceeded alert and records 100`() = runTest {
        coEvery { appSettingsDataStore.budgetAlertsEnabled } returns flowOf(true)
        coEvery { appSettingsDataStore.getBudgetAlertThreshold("wallet_1", fixedMonthKey) } returns 80

        val wallet = TestData.wallet(id = 1L, name = "Chính").copy(
            budgetLimit = Money(10_000_000L),
        )
        coEvery { walletRepository.getById(1L) } returns wallet
        every { getMonthlySummaryUseCase.invoke(2026, 9, 1L) } returns flowOf(summaryOf(10_500_000L))

        notifier.checkAndNotify(1L)

        coVerify(exactly = 1) {
            NotificationHelper.sendBudgetAlert(
                context = any(),
                isOverspent = true,
                spentFormatted = any(),
                limitFormatted = any(),
                percentage = 105,
            )
        }
        coVerify(exactly = 1) {
            appSettingsDataStore.recordBudgetAlertNotification("wallet_1", fixedMonthKey, 100)
        }
    }

    @Test
    fun `checkAndNotify when 80 percent already notified does not duplicate alert`() = runTest {
        coEvery { appSettingsDataStore.budgetAlertsEnabled } returns flowOf(true)
        coEvery { appSettingsDataStore.getBudgetAlertThreshold("wallet_1", fixedMonthKey) } returns 80

        val wallet = TestData.wallet(id = 1L, name = "Chính").copy(
            budgetLimit = Money(10_000_000L),
        )
        coEvery { walletRepository.getById(1L) } returns wallet
        every { getMonthlySummaryUseCase.invoke(2026, 9, 1L) } returns flowOf(summaryOf(8_800_000L))

        notifier.checkAndNotify(1L)

        coVerify(exactly = 0) {
            NotificationHelper.sendBudgetAlert(any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `checkAndNotify tracks per-wallet thresholds independently`() = runTest {
        val thresholds = mutableMapOf<Pair<String, String>, Int>()
        coEvery { appSettingsDataStore.budgetAlertsEnabled } returns flowOf(true)
        coEvery { appSettingsDataStore.getBudgetAlertThreshold(any(), any()) } answers {
            thresholds[firstArg<String>() to secondArg<String>()] ?: 0
        }
        coEvery { appSettingsDataStore.recordBudgetAlertNotification(any(), any(), any()) } answers {
            thresholds[firstArg<String>() to secondArg<String>()] = thirdArg()
        }

        val walletA = TestData.wallet(id = 1L, name = "Wallet A", budgetLimit = Money(10_000_000L))
        val walletB = TestData.wallet(id = 2L, name = "Wallet B", budgetLimit = Money(5_000_000L))
        coEvery { walletRepository.getById(1L) } returns walletA
        coEvery { walletRepository.getById(2L) } returns walletB
        every { getMonthlySummaryUseCase.invoke(2026, 9, 1L) } returns flowOf(summaryOf(10_500_000L))
        every { getMonthlySummaryUseCase.invoke(2026, 9, 2L) } returns flowOf(summaryOf(4_250_000L))

        notifier.checkAndNotify(1L)
        notifier.checkAndNotify(2L)

        coVerify(exactly = 1) {
            NotificationHelper.sendBudgetAlert(
                context = any(),
                isOverspent = true,
                spentFormatted = any(),
                limitFormatted = any(),
                percentage = 105,
            )
        }
        coVerify(exactly = 1) {
            NotificationHelper.sendBudgetAlert(
                context = any(),
                isOverspent = false,
                spentFormatted = any(),
                limitFormatted = any(),
                percentage = 85,
            )
        }
        coVerify(exactly = 1) {
            appSettingsDataStore.recordBudgetAlertNotification("wallet_1", fixedMonthKey, 100)
        }
        coVerify(exactly = 1) {
            appSettingsDataStore.recordBudgetAlertNotification("wallet_2", fixedMonthKey, 80)
        }
    }

    @Test
    fun `checkAndNotify with global budget aggregates multi-currency active wallets in VND`() = runTest {
        coEvery { appSettingsDataStore.budgetAlertsEnabled } returns flowOf(true)
        coEvery { appSettingsDataStore.getBudgetAlertThreshold("global", fixedMonthKey) } returns 0
        coEvery { budgetSettingsStore.settings } returns flowOf(
            BudgetSettings(monthlyBudgetCents = 10_000_000_00L), // 10,000,000 VND
        )

        val vndWallet = TestData.wallet(id = 1L, name = "VND Wallet", budgetLimit = null).copy(
            currencyCode = "VND",
            isArchived = false,
        )
        val usdWallet = TestData.wallet(id = 2L, name = "USD Wallet", budgetLimit = null).copy(
            currencyCode = "USD",
            isActive = false,
            isArchived = false,
        )
        val archivedWallet = TestData.wallet(id = 3L, name = "Old Wallet", budgetLimit = null).copy(
            currencyCode = "VND",
            isActive = false,
            isArchived = true,
        )
        coEvery { walletRepository.getById(1L) } returns vndWallet
        every { walletRepository.observeAll() } returns flowOf(listOf(vndWallet, usdWallet, archivedWallet))
        coEvery { currencyRateRepository.getVndRatesOrFallback(any()) } returns CurrencyRateSnapshot(
            baseCode = "VND",
            rates = mapOf(
                "VND" to BigDecimal.ONE,
                "USD" to BigDecimal("0.00004"), // 1 USD = 25,000 VND
            ),
            lastUpdatedUtc = "2026-09-15",
            nextUpdateEpochSeconds = 9_999_999_999L,
        )

        val transactions = listOf(
            TestData.transaction(
                id = 1L,
                amount = Money(6_000_000_00L), // 6,000,000 VND
                type = TransactionType.EXPENSE,
                walletId = 1L,
                occurredAt = fixedInstant,
            ),
            TestData.transaction(
                id = 2L,
                amount = Money(100_00L), // $100 -> 2,500,000 VND
                type = TransactionType.EXPENSE,
                walletId = 2L,
                occurredAt = fixedInstant,
            ),
            TestData.transaction(
                id = 3L,
                amount = Money(5_000_000_00L), // internal transfer: must be excluded
                type = TransactionType.EXPENSE,
                walletId = 1L,
                occurredAt = fixedInstant,
            ).copy(isInternalTransfer = true),
            TestData.transaction(
                id = 4L,
                amount = Money(9_000_000_00L), // income: must be excluded
                type = TransactionType.INCOME,
                walletId = 1L,
                occurredAt = fixedInstant,
            ),
            TestData.transaction(
                id = 5L,
                amount = Money(5_000_000_00L), // archived wallet: must be excluded
                type = TransactionType.EXPENSE,
                walletId = 3L,
                occurredAt = fixedInstant,
            ),
        )
        every { transactionRepository.observeByMonth(2026, 9) } returns flowOf(transactions)

        notifier.checkAndNotify(1L)

        coVerify(exactly = 1) {
            NotificationHelper.sendBudgetAlert(
                context = any(),
                isOverspent = false,
                spentFormatted = any(),
                limitFormatted = any(),
                percentage = 85,
            )
        }
        coVerify(exactly = 1) {
            appSettingsDataStore.recordBudgetAlertNotification("global", fixedMonthKey, 80)
        }
    }

    @Test
    fun `checkAndNotify with global budget falls back to getMonthlySummaryUseCase when transactionRepository is null`() = runTest {
        val legacyNotifier = BudgetAlertNotifier(
            appSettingsDataStore = appSettingsDataStore,
            budgetSettingsStore = budgetSettingsStore,
            walletRepository = walletRepository,
            getMonthlySummaryUseCase = getMonthlySummaryUseCase,
            context = context,
            clock = fixedClock,
            timeZone = TimeZone.UTC,
        )
        coEvery { appSettingsDataStore.budgetAlertsEnabled } returns flowOf(true)
        coEvery { appSettingsDataStore.getBudgetAlertThreshold("global", fixedMonthKey) } returns 0
        coEvery { budgetSettingsStore.settings } returns flowOf(BudgetSettings(monthlyBudgetCents = 10_000_000L))
        coEvery { walletRepository.getById(1L) } returns TestData.wallet(id = 1L, budgetLimit = null)
        every { getMonthlySummaryUseCase.invoke(2026, 9, null) } returns flowOf(summaryOf(8_200_000L))

        legacyNotifier.checkAndNotify(1L)

        coVerify(exactly = 1) {
            NotificationHelper.sendBudgetAlert(
                context = any(),
                isOverspent = false,
                spentFormatted = any(),
                limitFormatted = any(),
                percentage = 82,
            )
        }
        coVerify(exactly = 1) {
            appSettingsDataStore.recordBudgetAlertNotification("global", fixedMonthKey, 80)
        }
    }

    private fun summaryOf(expenseCents: Long) = GetMonthlySummaryUseCase.Summary(
        year = 2026,
        month = 9,
        totalIncome = Money.ZERO,
        totalExpense = Money(expenseCents),
        balance = Money(-expenseCents),
        byCategory = emptyMap(),
        byIncomeCategory = emptyMap(),
        transactions = emptyList(),
    )
}
