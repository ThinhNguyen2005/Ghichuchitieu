package com.notepay.service

import android.app.Notification
import android.app.NotificationManager
import android.os.Bundle
import android.service.notification.StatusBarNotification
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.google.common.truth.Truth.assertThat
import com.notepay.R
import com.notepay.core.common.AppLogger
import com.notepay.core.common.DiagnosticEvent
import com.notepay.domain.model.Category
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.model.Wallet
import com.notepay.domain.repository.WalletRepository
import com.notepay.domain.repository.BillSplitRepository
import com.notepay.domain.repository.SubscriptionRepository
import com.notepay.domain.usecase.AddTransactionUseCase
import com.notepay.domain.repository.TransactionRepository
import com.notepay.domain.usecase.SuggestCategoryUseCase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLog
import java.io.IOException

import org.junit.Rule
import org.junit.rules.TemporaryFolder
import com.notepay.MainDispatcherRule

import com.notepay.data.datastore.BudgetSettingsStore
import com.notepay.data.datastore.KnownBankApps
import com.notepay.data.datastore.NotificationCaptureStore
import com.notepay.domain.money.Money

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34])
class NotePayNotificationListenerServiceTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule(UnconfinedTestDispatcher())
    
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val walletRepository = mockk<WalletRepository>(relaxed = true)
    private val transactionRepository = mockk<TransactionRepository>(relaxed = true)
    private val billSplitRepository = mockk<BillSplitRepository>(relaxed = true)
    private val subscriptionRepository = mockk<SubscriptionRepository>(relaxed = true)
    private val budgetSettingsStore = mockk<BudgetSettingsStore>(relaxed = true)
    private lateinit var addTransaction: AddTransactionUseCase
    private lateinit var service: NotePayNotificationListenerService

    private val activeWallet = Wallet(
        id = 2L,
        name = "Ví ATM",
        initialBalance = Money.ZERO,
        iconKey = "bank",
        colorKey = "secondary",
        isActive = true
    )

    @Before
    fun setUp() {
        addTransaction = AddTransactionUseCase(
            transactionRepository,
            walletRepository,
            mainDispatcherRule.testDispatcher
        )
        val suggestCategoryUseCase = mockk<SuggestCategoryUseCase>(relaxed = true)
        every { suggestCategoryUseCase.suggest(any(), any()) } returns Category.DEFAULT_EXPENSE

        val controller = org.robolectric.Robolectric.buildService(NotePayNotificationListenerService::class.java)
        service = controller.get()

        service.databaseReadiness = mockk<com.notepay.data.local.DatabaseReadiness> {
            coEvery { ensureReady(any()) } returns true
        }
        service.walletRepository = walletRepository
        service.addTransaction = addTransaction
        service.billSplitRepository = billSplitRepository
        service.transactionRepository = transactionRepository
        service.subscriptionRepository = subscriptionRepository
        service.suggestCategoryUseCase = suggestCategoryUseCase
        service.ioDispatcher = mainDispatcherRule.testDispatcher
        service.budgetSettingsStore = budgetSettingsStore
//        service.trackAllBanks = true
        service.settingsLoaded = true
        service.enabledPackages = KnownBankApps.supportedPackages
        service.autoCaptureEnabled = true
        
        every { walletRepository.observeActive() } returns flowOf(activeWallet)
        every { walletRepository.observeAll() } returns flowOf(emptyList())
        every { billSplitRepository.observeUnpaid() } returns flowOf(emptyList())
        every { subscriptionRepository.observeAll() } returns flowOf(emptyList())
    }

    @Test
    fun `onNotificationPosted parses TPBank notification and inserts transaction`() = runTest {
        val extras = Bundle().apply {
            putString("android.title", "TPBank")
            putString("android.text", """
                (TPBank): 14/06/26;05:51
                TK: xxxx1234
                PS: -50,000VND
                SD: 2,450,000VND
                SD KHA DUNG: 2,450,000VND
                ND: Mua ca phe chieu
                SO GD: 987654322
                05:51
            """.trimIndent())
        }
        val notification = Notification().apply {
            this.extras = extras
        }
        val sbn = StatusBarNotification(
            "com.tpbank",
            "com.tpbank",
            1,
            "tag",
            1000,
            1000,
            0, // score
            notification,
            android.os.Process.myUserHandle(),
            System.currentTimeMillis()
        )
        
        coEvery { walletRepository.getById(activeWallet.id) } returns activeWallet
        val capturedTransactions = mutableListOf<Transaction>()
        coEvery { transactionRepository.upsert(capture(capturedTransactions)) } returns 1L

        // A blocked migration must not write or reserve the notification's dedupe key.
        coEvery { service.databaseReadiness.ensureReady(any()) } returns false
        service.onNotificationPosted(sbn)
        testScheduler.advanceUntilIdle()
        coVerify(exactly = 0) { transactionRepository.upsert(any()) }

        // After an explicit storage recovery, the same event can be processed.
        coEvery { service.databaseReadiness.ensureReady(any()) } returns true
        service.onNotificationPosted(sbn)
        testScheduler.advanceUntilIdle()

        // Verify transaction added
        coVerify(exactly = 1) { transactionRepository.upsert(any()) }
        assertThat(capturedTransactions).hasSize(1)
        
        val tx = capturedTransactions.first()
        assertThat(tx.amount).isEqualTo(Money(50_000_00)) // 50,000 đ
        assertThat(tx.type).isEqualTo(TransactionType.EXPENSE)
        assertThat(tx.category).isEqualTo(Category.DEFAULT_EXPENSE)
        assertThat(tx.note).isEqualTo("Mua ca phe chieu")
        assertThat(tx.walletId).isEqualTo(activeWallet.id)
    }

    @Test
    fun `onNotificationPosted parses synthetic TPBank screenshot-shaped notification`() = runTest {
        val extras = Bundle().apply {
            putString("android.title", "TPBank Mobile")
            putString("android.text", """
                (TPBank): 14/06/26;06:25
                TK: xxxx0000000
                PS:-30.000VND
                SD: 410.054VND
                SD KHA DUNG: 410.054VND
                ND: NAP TIEN VI MOMO - 0000000000
                - 000000000001
                SO GD: TESTREF000000001
            """.trimIndent())
        }
        val notification = Notification().apply {
            this.extras = extras
        }
        val sbn = StatusBarNotification(
            "com.tpbank",
            "com.tpbank",
            3,
            "tag",
            1000,
            1000,
            0,
            notification,
            android.os.Process.myUserHandle(),
            System.currentTimeMillis()
        )
        
        coEvery { walletRepository.getById(activeWallet.id) } returns activeWallet
        val capturedTransactions = mutableListOf<Transaction>()
        coEvery { transactionRepository.upsert(capture(capturedTransactions)) } returns 1L

        service.onNotificationPosted(sbn)
        testScheduler.advanceUntilIdle()

        coVerify(exactly = 1) { transactionRepository.upsert(any()) }
        assertThat(capturedTransactions).hasSize(1)
        
        val tx = capturedTransactions.first()
        assertThat(tx.amount).isEqualTo(Money(30_000_00)) // 30.000 đ
        assertThat(tx.type).isEqualTo(TransactionType.EXPENSE)
        assertThat(tx.note).isEqualTo("NAP TIEN VI MOMO - 0000000000")
        assertThat(tx.walletId).isEqualTo(activeWallet.id)
    }

    @Test
    fun `onNotificationPosted parses InboxStyle notification using textLines`() = runTest {
        val extras = Bundle().apply {
            putString("android.title", "TPBank Mobile")
            putString("android.text", "(TPBank): 14/06/26;06:25...")
            putCharSequenceArray("android.textLines", arrayOf(
                "(TPBank): 14/06/26;06:25",
                "TK: xxxx0000000",
                "PS:-30.000VND",
                "SD: 410.054VND",
                "SD KHA DUNG: 410.054VND",
                "ND: NAP TIEN VI MOMO - 0000000000",
                "- 000000000001",
                "SO GD: TESTREF000000001"
            ))
        }
        val notification = Notification().apply {
            this.extras = extras
        }
        val sbn = StatusBarNotification(
            "com.tpbank",
            "com.tpbank",
            4,
            "tag",
            1000,
            1000,
            0,
            notification,
            android.os.Process.myUserHandle(),
            System.currentTimeMillis()
        )
        
        coEvery { walletRepository.getById(activeWallet.id) } returns activeWallet
        val capturedTransactions = mutableListOf<Transaction>()
        coEvery { transactionRepository.upsert(capture(capturedTransactions)) } returns 1L

        service.onNotificationPosted(sbn)
        testScheduler.advanceUntilIdle()

        coVerify(exactly = 1) { transactionRepository.upsert(any()) }
        assertThat(capturedTransactions).hasSize(1)
        
        val tx = capturedTransactions.first()
        assertThat(tx.amount).isEqualTo(Money(30_000_00)) // 30.000 đ
        assertThat(tx.type).isEqualTo(TransactionType.EXPENSE)
        assertThat(tx.note).isEqualTo("NAP TIEN VI MOMO - 0000000000")
    }

    @Test
    fun `capture write failure never posts private exception details`() = runTest {
        val marker = "FAKE_NOTE 76501 FAKE_BALANCE FAKE_NAME FAKE_ACCOUNT FAKE_OCR " +
            "FAKE_NOTIFICATION marker@example.invalid FAKE_TOKEN"
        val notification = Notification().apply {
            extras = Bundle().apply {
                putString(Notification.EXTRA_TITLE, "TPBank")
                putString(Notification.EXTRA_TEXT, """
                    (TPBank): 14/06/26;05:51
                    TK: xxxx0001
                    PS: -50,000VND
                    SD: 2,450,000VND
                    ND: Synthetic purchase
                    SO GD: FIXTURE0008
                """.trimIndent())
            }
        }
        val sbn = StatusBarNotification(
            "com.tpbank", "com.tpbank", 84, "fixture", 1000, 1000, 0,
            notification, android.os.Process.myUserHandle(), System.currentTimeMillis(),
        )
        coEvery { walletRepository.getById(activeWallet.id) } returns activeWallet
        coEvery { transactionRepository.upsert(any()) } throws IOException(marker)
        service.createNotificationChannel()

        service.onNotificationPosted(sbn)
        testScheduler.advanceUntilIdle()

        coVerify(exactly = 1) { transactionRepository.upsert(any()) }
        val manager = checkNotNull(service.getSystemService(NotificationManager::class.java))
        val posted = checkNotNull(shadowOf(manager).getNotification(NotePayNotificationListenerService.NOTIFICATION_ID + 1))
        assertThat(posted.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            .isEqualTo(service.getString(R.string.error_record_transaction))
        assertThat(posted.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            .isEqualTo(service.getString(R.string.notif_capture_error_retry))
        // Check individual synthetic tokens too; truncating a multi-field error must not leak a subset.
        marker.split(' ').forEach { token ->
            assertThat(posted.extras.toString()).doesNotContain(token)
            assertThat(posted.publicVersion?.extras.toString()).doesNotContain(token)
        }
        val diagnostics = ShadowLog.getLogsForTag(AppLogger.TAG)
        assertThat(diagnostics.map { it.msg }).contains(DiagnosticEvent.CAPTURE_SAVE_FAILED.name)
        assertThat(diagnostics.all { entry -> entry.throwable == null && DiagnosticEvent.entries.any { it.name == entry.msg } })
            .isTrue()
    }

    @Test
    fun `onNotificationPosted rejects promotional and balance-only content from an enabled bank`() = runTest {
        val storeJob = SupervisorJob()
        val rawStore = PreferenceDataStoreFactory.create(
            scope = CoroutineScope(storeJob + StandardTestDispatcher(testScheduler)),
            produceFile = { temporaryFolder.root.resolve("capture.preferences_pb") },
        )
        try {
            service.notificationCaptureStore = NotificationCaptureStore(rawStore)
            val bank = KnownBankApps.TPBANK_PACKAGE
            assertThat(KnownBankApps.isSupported(bank)).isTrue()
            assertThat(service.enabledPackages).contains(bank)
            coEvery { walletRepository.getById(activeWallet.id) } returns activeWallet
            val capturedTransactions = mutableListOf<Transaction>()
            coEvery { transactionRepository.upsert(capture(capturedTransactions)) } returns 1L

            // A plausible transaction amount would parse, but promotional content must be rejected.
            val promotion = transferNotification(
                bank, "TPBank Mobile", "+50,000", "Khuyen mai voucher", "TEST-PROMO",
            )
            val balanceOnly = validTransactionNotification(bank)
            balanceOnly.notification.extras.putString("android.text", "So du: 1,000,000 VND")
            service.onNotificationPosted(promotion)
            service.onNotificationPosted(balanceOnly)
            testScheduler.advanceUntilIdle()

            coVerify(exactly = 0) { transactionRepository.upsert(any()) }
            assertThat(rawStore.data.first()[NotificationCaptureStore.DEDUPE_KEY].orEmpty()).isEmpty()
            assertThat(rawStore.data.first()[NotificationCaptureStore.PENDING_KEY].orEmpty()).isEmpty()

            // Same enabled bank, actual transaction; prove capture isn't globally disabled.
            service.onNotificationPosted(
                transferNotification(bank, "TPBank Mobile", "+50,000", "Nhan tien", "TEST-VALID"),
            )
            testScheduler.advanceUntilIdle()

            coVerify(exactly = 1) { transactionRepository.upsert(any()) }
            assertThat(capturedTransactions.single().amount).isEqualTo(Money(50_000_00L))
            assertThat(capturedTransactions.single().type).isEqualTo(TransactionType.INCOME)
            assertThat(rawStore.data.first()[NotificationCaptureStore.DEDUPE_KEY].orEmpty()).hasSize(1)
            assertThat(rawStore.data.first()[NotificationCaptureStore.PENDING_KEY].orEmpty()).isEmpty()
        } finally {
            storeJob.cancelAndJoin()
        }
    }

    @Test
    fun `onNotificationPosted ignores ordinary notification from NotePay package`() = runTest {
        val ownPackage = service.applicationContext.packageName
        val ownNotification = validTransactionNotification(ownPackage)

        coEvery { walletRepository.getById(activeWallet.id) } returns activeWallet
        val capturedTransactions = mutableListOf<Transaction>()
        coEvery { transactionRepository.upsert(capture(capturedTransactions)) } returns 1L

        // Ensure the fixture is the actual installed variant, not an unrelated unsupported package.
        assertThat(ownNotification.packageName).isEqualTo(ownPackage)
        assertThat(service.resolveSourcePackage(ownNotification)).isNull()
        service.onNotificationPosted(ownNotification)
        testScheduler.advanceUntilIdle()

        coVerify(exactly = 0) { transactionRepository.upsert(any()) }
        assertThat(capturedTransactions).isEmpty()

        val bankNotification = validTransactionNotification(KnownBankApps.TPBANK_PACKAGE)
        assertThat(service.resolveSourcePackage(bankNotification)).isEqualTo(KnownBankApps.TPBANK_PACKAGE)
        service.onNotificationPosted(bankNotification)
        testScheduler.advanceUntilIdle()

        coVerify(exactly = 1) { transactionRepository.upsert(any()) }
        assertThat(capturedTransactions.single().amount).isEqualTo(Money(30_000_00L))
    }

    @Test
    fun `onNotificationPosted falls back to first wallet when no active wallet is set`() = runTest {
        every { walletRepository.observeActive() } returns flowOf(null)
        every { walletRepository.observeAll() } returns flowOf(listOf(activeWallet))
        
        val extras = Bundle().apply {
            putString("android.title", "TPBank Mobile")
            putString("android.text", "(TPBank): 14/06/26;06:25\nPS:-30.000VND\nND: NAP TIEN VI MOMO")
        }
        val notification = Notification().apply { this.extras = extras }
        val sbn = StatusBarNotification(
            "com.tpbank", "com.tpbank", 3, "tag", 1000, 1000, 0,
            notification, android.os.Process.myUserHandle(), System.currentTimeMillis()
        )
        
        val capturedTransactions = mutableListOf<Transaction>()
        coEvery { transactionRepository.upsert(capture(capturedTransactions)) } returns 1L

        service.onNotificationPosted(sbn)
        testScheduler.advanceUntilIdle()

        coVerify(exactly = 1) { transactionRepository.upsert(any()) }
        assertThat(capturedTransactions).hasSize(1)
        assertThat(capturedTransactions.first().walletId).isEqualTo(activeWallet.id)
    }

    @Test
    fun `onNotificationPosted auto creates default wallet when database is completely empty`() = runTest {
        every { walletRepository.observeActive() } returns flowOf(null)
        every { walletRepository.observeAll() } returns flowOf(emptyList())
        coEvery { walletRepository.upsert(any()) } returns 99L
        
        val extras = Bundle().apply {
            putString("android.title", "TPBank Mobile")
            putString("android.text", "(TPBank): 14/06/26;06:25\nPS:-30.000VND\nND: NAP TIEN VI MOMO")
        }
        val notification = Notification().apply { this.extras = extras }
        val sbn = StatusBarNotification(
            "com.tpbank", "com.tpbank", 3, "tag", 1000, 1000, 0,
            notification, android.os.Process.myUserHandle(), System.currentTimeMillis()
        )
        
        val capturedTransactions = mutableListOf<Transaction>()
        coEvery { transactionRepository.upsert(capture(capturedTransactions)) } returns 1L

        service.onNotificationPosted(sbn)
        testScheduler.advanceUntilIdle()

        coVerify(exactly = 1) { walletRepository.upsert(any()) }
        coVerify(exactly = 1) { walletRepository.setActive(99L) }
        coVerify(exactly = 1) { transactionRepository.upsert(any()) }
        assertThat(capturedTransactions).hasSize(1)
        assertThat(capturedTransactions.first().walletId).isEqualTo(99L)
    }

    @Test
    fun `onNotificationPosted ignores TPBank when master capture is off`() = runTest {
        service.autoCaptureEnabled = false

        service.onNotificationPosted(validTransactionNotification("com.tpbank"))
        testScheduler.advanceUntilIdle()

        coVerify(exactly = 0) { transactionRepository.upsert(any()) }
    }

    @Test
    fun `onNotificationPosted ignores TPBank when its package is disabled`() = runTest {
        service.enabledPackages = emptySet()

        service.onNotificationPosted(validTransactionNotification("com.tpbank"))
        testScheduler.advanceUntilIdle()

        coVerify(exactly = 0) { transactionRepository.upsert(any()) }
    }

    @Test
    fun `onNotificationPosted ignores unrecognised source even when legacy settings enabled it`() = runTest {
        service.enabledPackages = setOf("com.unknown.bank")

        service.onNotificationPosted(validTransactionNotification("com.unknown.bank"))
        testScheduler.advanceUntilIdle()

        coVerify(exactly = 0) { transactionRepository.upsert(any()) }
    }

    @Test
    fun `onNotificationPosted routes verified VCB MB and VietinBank packages`() = runTest {
        listOf("com.VCB", "com.mbmobile", "com.vietinbank.ipay").forEach { packageName ->
            service.onNotificationPosted(validTransactionNotification(packageName))
            testScheduler.advanceUntilIdle()
        }

        coVerify(exactly = 3) { transactionRepository.upsert(any()) }
    }

    @Test
    fun `onNotificationPosted links matched cross-bank transfer via linkAsInternalTransferPair`() = runTest {
        val tpBankWallet = activeWallet.copy(id = 1L, name = "Ví TPBank", linkedPackageName = "com.tpbank")
        val vcbWallet = activeWallet.copy(id = 2L, name = "Ví VCB", isActive = false, linkedPackageName = "com.VCB")
        every { walletRepository.observeAll() } returns flowOf(listOf(tpBankWallet, vcbWallet))
        coEvery { walletRepository.getById(tpBankWallet.id) } returns tpBankWallet
        coEvery { walletRepository.getById(vcbWallet.id) } returns vcbWallet
        coEvery { transactionRepository.upsert(any()) } returns 101L

        val linkedCounterSlot = slot<Transaction>()
        coEvery {
            transactionRepository.linkAsInternalTransferPair(101L, capture(linkedCounterSlot))
        } returns Result.success(101L to 102L)

        service.onNotificationPosted(
            transferNotification("com.tpbank", "TPBank Mobile", "-50,000", "Chuyen tien sang VCB", "111"),
        )
        testScheduler.advanceUntilIdle()
        service.onNotificationPosted(
            transferNotification("com.VCB", "Vietcombank", "+50,000", "Nhan tien tu TPBank", "222"),
        )
        testScheduler.advanceUntilIdle()

        coVerify(exactly = 1) { transactionRepository.upsert(any()) }
        coVerify(exactly = 1) { transactionRepository.linkAsInternalTransferPair(101L, any()) }
        val counter = linkedCounterSlot.captured
        assertThat(counter.id).isEqualTo(0L)
        assertThat(counter.amount).isEqualTo(Money(50_000_00L))
        assertThat(counter.type).isEqualTo(TransactionType.INCOME)
        assertThat(counter.category).isEqualTo(Category.OTHER)
        assertThat(counter.walletId).isEqualTo(vcbWallet.id)
        assertThat(counter.isAutoCapture).isTrue()
        assertThat(counter.isInternalTransfer).isFalse()
        assertThat(counter.transferGroupId).isNull()
    }

    @Test
    fun `onNotificationPosted falls back to standard capture when linkAsInternalTransferPair fails`() = runTest {
        val tpBankWallet = activeWallet.copy(id = 1L, name = "Ví TPBank", linkedPackageName = "com.tpbank")
        val vcbWallet = activeWallet.copy(id = 2L, name = "Ví VCB", isActive = false, linkedPackageName = "com.VCB")
        every { walletRepository.observeAll() } returns flowOf(listOf(tpBankWallet, vcbWallet))
        coEvery { walletRepository.getById(tpBankWallet.id) } returns tpBankWallet
        coEvery { walletRepository.getById(vcbWallet.id) } returns vcbWallet

        val upserted = mutableListOf<Transaction>()
        coEvery { transactionRepository.upsert(capture(upserted)) } returnsMany listOf(101L, 103L)
        coEvery {
            transactionRepository.linkAsInternalTransferPair(101L, any())
        } returns Result.failure(IllegalStateException("existing leg missing"))

        service.onNotificationPosted(
            transferNotification("com.tpbank", "TPBank Mobile", "-50,000", "Chuyen tien sang VCB", "333"),
        )
        testScheduler.advanceUntilIdle()
        service.onNotificationPosted(
            transferNotification("com.VCB", "Vietcombank", "+50,000", "Nhan tien tu TPBank", "444"),
        )
        testScheduler.advanceUntilIdle()

        coVerify(exactly = 1) { transactionRepository.linkAsInternalTransferPair(101L, any()) }
        coVerify(exactly = 2) { transactionRepository.upsert(any()) }
        assertThat(upserted).hasSize(2)
        assertThat(upserted[1].walletId).isEqualTo(vcbWallet.id)
        assertThat(upserted[1].type).isEqualTo(TransactionType.INCOME)
        assertThat(upserted[1].amount).isEqualTo(Money(50_000_00L))
        assertThat(upserted[1].isInternalTransfer).isFalse()
    }

    @Test
    fun `onNotificationPosted skips transfer link when both notifications target same wallet`() = runTest {
        coEvery { walletRepository.getById(activeWallet.id) } returns activeWallet
        coEvery { transactionRepository.upsert(any()) } returnsMany listOf(101L, 102L)

        service.onNotificationPosted(
            transferNotification("com.tpbank", "TPBank Mobile", "-50,000", "Chuyen tien", "555"),
        )
        testScheduler.advanceUntilIdle()
        service.onNotificationPosted(
            transferNotification("com.VCB", "Vietcombank", "+50,000", "Nhan tien", "666"),
        )
        testScheduler.advanceUntilIdle()

        coVerify(exactly = 0) { transactionRepository.linkAsInternalTransferPair(any(), any()) }
        coVerify(exactly = 2) { transactionRepository.upsert(any()) }
    }

    private fun transferNotification(
        packageName: String,
        title: String,
        signedAmount: String,
        note: String,
        txCode: String,
    ): StatusBarNotification {
        val extras = Bundle().apply {
            putString("android.title", title)
            putString(
                "android.text",
                """
                    ($title): 14/06/26;10:00
                    TK: xxxx1234
                    PS: ${signedAmount}VND
                    SD: 1,000,000VND
                    ND: $note
                    SO GD: $txCode
                """.trimIndent(),
            )
        }
        val notification = Notification().apply { this.extras = extras }
        return StatusBarNotification(
            packageName, packageName, txCode.hashCode(), "transfer-test", 1000, 1000, 0,
            notification, android.os.Process.myUserHandle(), System.currentTimeMillis(),
        )
    }

    private fun validTransactionNotification(packageName: String): StatusBarNotification {
        val extras = Bundle().apply {
            putString("android.title", "TPBank Mobile")
            putString("android.text", "(TPBank): 14/06/26;06:25\nPS:-30.000VND\nND: TEST")
        }
        val notification = Notification().apply { this.extras = extras }
        return StatusBarNotification(
            packageName, packageName, 9, "gate-test", 1000, 1000, 0,
            notification, android.os.Process.myUserHandle(), System.currentTimeMillis(),
        )
    }
}


