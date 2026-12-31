package com.notepay.service

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.content.Context
import com.notepay.BuildConfig
import com.notepay.R
import com.notepay.data.local.DatabaseReadiness
import com.notepay.data.local.LedgerAuthority
import com.notepay.data.local.QuarantineStatus
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import com.notepay.data.datastore.AutoCaptureSettingsStore
import com.notepay.data.datastore.KnownBankApps
import com.notepay.data.datastore.BudgetSettingsStore
import com.notepay.data.datastore.NotificationCaptureStore
import com.notepay.data.datastore.PendingBankNotification
import com.notepay.di.IoDispatcher
import com.notepay.domain.model.BillSplit
import com.notepay.domain.model.Category
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionNotePolicy
import com.notepay.domain.model.TransactionType
import com.notepay.domain.model.Wallet
import com.notepay.domain.notification.ClassifiedNotification
import com.notepay.domain.notification.NotificationClassifier
import com.notepay.domain.notification.NotificationDecision
import com.notepay.domain.notification.ParsedNotification
import com.notepay.domain.repository.WalletRepository
import com.notepay.domain.usecase.AddTransactionUseCase
import com.notepay.domain.usecase.SuggestCategoryUseCase
import com.notepay.core.common.util.StringUtils
import com.notepay.core.designsystem.util.localizedName
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

@AndroidEntryPoint
class NotePayNotificationListenerService : NotificationListenerService() {

    @Inject
    lateinit var databaseReadiness: DatabaseReadiness

    @Inject lateinit var ledgerAuthority: LedgerAuthority
    @Inject lateinit var quarantineStatus: QuarantineStatus

    internal val storageFailureReported = AtomicBoolean(false)

    @Inject
    lateinit var addTransaction: AddTransactionUseCase

    @Inject
    lateinit var walletRepository: WalletRepository

    @Inject
    lateinit var billSplitRepository: com.notepay.domain.repository.BillSplitRepository

    @Inject
    lateinit var transactionRepository: com.notepay.domain.repository.TransactionRepository

    @Inject
    lateinit var subscriptionRepository: com.notepay.domain.repository.SubscriptionRepository

    @Inject
    lateinit var suggestCategoryUseCase: SuggestCategoryUseCase

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    @Inject
    lateinit var autoCaptureSettingsStore: AutoCaptureSettingsStore

    @Inject
    lateinit var budgetSettingsStore: BudgetSettingsStore

    @Inject
    lateinit var notificationCaptureStore: NotificationCaptureStore

    private val job = SupervisorJob()
    private val serviceScope: CoroutineScope
        get() = CoroutineScope(job + ioDispatcher)
    private val captureJob = SupervisorJob(job)
    private val captureScope: CoroutineScope
        get() = CoroutineScope(captureJob + ioDispatcher)

    // Fail closed until the first DataStore value is loaded.
    @Volatile internal var settingsLoaded = false
    @Volatile internal var enabledPackages: Set<String> = emptySet()
    @Volatile internal var autoCaptureEnabled = false
    @Volatile internal var monthlyBudgetCents = 0L

    // Pending Transfer cache for Internal Transfer leg matching (Case 7)
    private val pendingTransferCache = ConcurrentHashMap<Long, PendingTransfer>()
    private val processedNotificationKeys = ConcurrentHashMap<String, Long>()

    data class PendingTransfer(
        val amountCents: Long,
        val type: TransactionType,
        val timestamp: Long,
        val transactionId: Long,
        val packageName: String,
        val walletId: Long = 0L,
        val origin: LedgerAuthority.Permit,
    )

    companion object {
        internal const val CHANNEL_ID = "notepay_local_parse"
        internal const val NOTIFICATION_ID = 99
        internal const val NOTIFICATION_DEDUP_WINDOW_MILLIS = 2 * 60 * 1000L
        internal const val TRANSFER_MATCH_WINDOW_MILLIS = 60_000L

        @Volatile
        var isConnected = false

        fun heal(context: Context) {
            val flat = android.provider.Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
            val isEnabled = flat != null && flat.contains(context.packageName)
            if (isEnabled && !isConnected) {
                if (BuildConfig.DEBUG) android.util.Log.d("NotePayNotif", "Listener rebind requested")
                val pm = context.packageManager
                val componentName = android.content.ComponentName(context, NotePayNotificationListenerService::class.java)
                pm.setComponentEnabledSetting(
                    componentName,
                    android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    android.content.pm.PackageManager.DONT_KILL_APP
                )
                pm.setComponentEnabledSetting(
                    componentName,
                    android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    android.content.pm.PackageManager.DONT_KILL_APP
                )
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()

        serviceScope.launch {
            autoCaptureSettingsStore.settings.collect { settings ->
                val supportedEnabledPackages =
                    KnownBankApps.normalizeSupportedPackages(settings.enabledPackages)
                val capturePolicyChanged = settingsLoaded &&
                    (autoCaptureEnabled != settings.autoCaptureEnabled ||
                        enabledPackages != supportedEnabledPackages)

                settingsLoaded = false
                if (capturePolicyChanged) {
                    captureJob.cancelChildren()
                    pendingTransferCache.clear()
                }
                autoCaptureEnabled = settings.autoCaptureEnabled
                enabledPackages = supportedEnabledPackages
                settingsLoaded = true
                ledgerAuthority.permit.value?.let { reviewPendingForOrigin(it) }
            }
        }

        serviceScope.launch {
            var prior = ledgerAuthority.permit.value
            ledgerAuthority.permit.collect { next ->
                if (next !== prior) {
                    prior = next
                    captureJob.cancelChildren()
                    pendingTransferCache.clear()
                    cancelPriorCaptureNotifications()
                    if (next!=null) reviewPendingForOrigin(next)
                }
            }
        }

        serviceScope.launch {
            budgetSettingsStore.settings.collect { settings ->
                monthlyBudgetCents = settings.monthlyBudgetCents
            }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        isConnected = true
        debugLog("NotificationListenerService Connected")
        ledgerAuthority.permit.value?.let { permit ->
            serviceScope.launch { reviewPendingForOrigin(permit) }
        }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        isConnected = false
        debugLog("NotificationListenerService Disconnected")
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        val packageName = resolveSourcePackage(sbn) ?: return
        if (!isCaptureAllowed(packageName)) return

        // Capture the admission identity synchronously, before dispatch/parsing.
        // A queued callback must never acquire a later session/restore permit.
        val origin = ledgerAuthority.permit.value ?: return
        captureScope.launch {
            try {
                ledgerAuthority.withOrigin(origin) capture@{
                    if (!isCaptureAllowed(packageName)) return@capture
                    val extras = sbn?.notification?.extras ?: return@capture
                    val title = extras.getCharSequence("android.title")?.toString()
                    val textToParse = extractNotificationBody(extras)
                    if (!isPotentiallyTransaction(textToParse)) return@capture
                    val classification = classifyNotification(
                        packageName, title, textToParse,
                        if (::notificationCaptureStore.isInitialized) notificationCaptureStore else null,
                        scopeFingerprint = { scopedCaptureFingerprint(origin, it) },
                    )
                    if (classification.decision == NotificationDecision.REJECTED) return@capture
                    val parsedResult = classification.parsed ?: return@capture
                    if (!ensureStorageReadyForCapture()) return@capture
                    ledgerAuthority.requireCurrent(origin)
                    if (!reserveNotificationKey(classification.dedupeKey.orEmpty())) return@capture
                    val parsed = parsedResult.copy(sourcePackage = packageName)
                    val wallets = walletRepository.observeAll().firstOrNull() ?: emptyList()
                    ledgerAuthority.requireCurrent(origin)
                    val walletToUse = resolveTargetWallet(packageName, wallets) ?: return@capture
                    ledgerAuthority.requireCurrent(origin)
                    // Shared capture requires a verified live actor, never a cached
                    // wallet selected under an unverified or later account.
                    if (walletToUse.isShared && origin.accountScope == null) return@capture
                    if (classification.decision == NotificationDecision.PENDING) {
                        handlePendingCapture(origin, classification, parsed, walletToUse)
                        return@capture
                    }
                    val currentTime = System.currentTimeMillis()
                    pendingTransferCache.entries.removeIf {
                        it.value.origin !== origin || currentTime - it.value.timestamp > TRANSFER_MATCH_WINDOW_MILLIS
                    }
                    if (tryHandleMatchedTransfer(origin, classification, parsed, walletToUse, wallets, currentTime)) return@capture
                    if (tryHandleDebtRepayment(origin, parsed, textToParse, walletToUse, packageName, currentTime)) return@capture
                    saveStandardAutoTransaction(origin, parsed, walletToUse, packageName, currentTime)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Closed/superseded origin or storage failure: no automatic rebind/retry.
                debugLog("Capture admission or storage unavailable")
            }
        }
    }

    private fun scopedCaptureFingerprint(origin: LedgerAuthority.Permit, value: String): String =
        MessageDigest.getInstance("SHA-256").digest(
            ("capture:v1:${origin.epoch}:${origin.accountScope ?: "LOCAL"}:$value").encodeToByteArray()
        ).toHexString()


    private suspend fun resolveTargetWallet(packageName: String, wallets: List<Wallet>): Wallet? {
        val primaryPkg = KnownBankApps.getPrimaryPackageName(packageName)
        val linkedWallet = wallets.find {
            KnownBankApps.getPrimaryPackageName(it.linkedPackageName.orEmpty()) == primaryPkg
        }
        val activeLocal = walletRepository.observeActive().firstOrNull()?.takeIf { !it.isShared && it.remoteId==null }
        val existingWallet = linkedWallet ?: activeLocal ?: wallets.firstOrNull { !it.isShared && it.remoteId==null }
        if (existingWallet != null) return existingWallet

        if (::quarantineStatus.isInitialized && (quarantineStatus.summary.firstOrNull()?.total ?: 0L)>0L) return null
        debugLog("Database trống ví, tiến hành tự động tạo ví mặc định.")
        val defaultWallet = Wallet.default()
        val newId = walletRepository.upsert(defaultWallet)
        walletRepository.setActive(newId)
        return defaultWallet.copy(id = newId)
    }

    /** Re-notify only currently verified, unexpired rows with exact durable origin. */
    private suspend fun reviewPendingForOrigin(origin: LedgerAuthority.Permit) {
        if (!settingsLoaded || !autoCaptureEnabled || !::notificationCaptureStore.isInitialized) return
        try {
            ledgerAuthority.withOrigin(origin) {
                for (pending in notificationCaptureStore.pendingForOrigin(origin.epoch,origin.accountScope)) {
                    if (!isCaptureAllowed(pending.primaryPackageName)) continue
                    val wallet=walletRepository.getById(pending.walletId) ?: continue
                    ledgerAuthority.requireCurrent(origin)
                    showPendingTransactionNotification(origin,pending,wallet.name)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Pending rows stay durable; never rebind a later epoch or expose unknown owner records.
        }
    }

    private suspend fun handlePendingCapture(
        origin: LedgerAuthority.Permit,
        classification: ClassifiedNotification,
        parsed: ParsedNotification,
        walletToUse: Wallet,
    ) {
        if (!::notificationCaptureStore.isInitialized) return
        val pending = PendingBankNotification(
            id = UUID.randomUUID().toString(),
            fingerprint = classification.fingerprint.orEmpty(),
            dedupeKey = classification.dedupeKey.orEmpty(),
            amountCents = parsed.amount.amountInCents,
            type = parsed.type,
            note = NotificationCaptureStore.sanitizeNote(parsed.note),
            walletId = walletToUse.id,
            primaryPackageName = classification.primaryPackageName.orEmpty(),
            createdAtMillis = System.currentTimeMillis(),
            ledgerEpoch = origin.epoch,
            originAccountScope = origin.accountScope,
        )
        ledgerAuthority.requireCurrent(origin)
        if (notificationCaptureStore.savePending(pending)) {
            showPendingTransactionNotification(
                origin = origin,
                pending = pending,
                walletName = walletToUse.name,
            )
        }
    }

    private suspend fun tryHandleMatchedTransfer(
        origin: LedgerAuthority.Permit,
        classification: ClassifiedNotification,
        parsed: ParsedNotification,
        walletToUse: Wallet,
        wallets: List<Wallet>,
        currentTime: Long,
    ): Boolean {
        val matchingKey = pendingTransferCache.entries.firstOrNull { (_, pending) ->
            pending.origin === origin && isMatchingPendingTransfer(pending, parsed, walletToUse, currentTime)
        }?.key ?: return false

        val matchedTransferPending = pendingTransferCache.remove(matchingKey) ?: return false
        val matchedWallet=walletRepository.getById(matchedTransferPending.walletId)
        if (walletToUse.isShared || matchedWallet==null || matchedWallet.isShared ||
            walletToUse.remoteId!=null || matchedWallet.remoteId!=null
        ) {
            // Do not silently reinterpret a detected shared pair as another auto-posted ordinary leg.
            // Preserve the current leg for explicit human review; earlier recorded history stays intact.
            handlePendingCapture(origin,classification,parsed,walletToUse)
            return true
        }
        val counterTx = Transaction(
            id = 0L,
            amount = parsed.amount,
            type = parsed.type,
            category = Category.OTHER,
            note = parsed.note,
            occurredAt = Clock.System.now(),
            walletId = walletToUse.id,
            isAutoCapture = true,
            isInternalTransfer = false,
            transferGroupId = null,
        )
        val linkResult = transactionRepository.linkAsInternalTransferPair(matchingKey, counterTx)
        if (linkResult.isFailure) {
            debugLog("Failed to link internal transfer pair")
            return false
        }
        debugLog("Phát hiện chuyển khoản nội bộ thành công!")

        val matchedPrimary = KnownBankApps.getPrimaryPackageName(matchedTransferPending.packageName)
        val sourceWallet = wallets.find {
            matchedTransferPending.walletId != 0L && it.id == matchedTransferPending.walletId
        } ?: wallets.find {
            KnownBankApps.getPrimaryPackageName(it.linkedPackageName.orEmpty()) == matchedPrimary
        }
        val sourceWalletName = sourceWallet?.name ?: getString(R.string.notif_source_wallet_fallback)
        val fromWallet = if (parsed.type == TransactionType.EXPENSE) walletToUse.name else sourceWalletName
        val toWallet = if (parsed.type == TransactionType.INCOME) walletToUse.name else sourceWalletName

        showInternalTransferNotification(origin, parsed.amount.amountInCents, fromWallet, toWallet)
        return true
    }

    private suspend fun tryHandleDebtRepayment(
        origin: LedgerAuthority.Permit,
        parsed: ParsedNotification,
        textToParse: String?,
        walletToUse: Wallet,
        packageName: String,
        currentTime: Long,
    ): Boolean {
        if (parsed.type != TransactionType.INCOME) return false
        val unpaidSplits = billSplitRepository.observeUnpaid().firstOrNull() ?: emptyList()
        if (unpaidSplits.isEmpty()) return false
        val cleanText = StringUtils.removeVietnameseAccents(textToParse.orEmpty()).uppercase(Locale.ROOT)

        // 1. Khớp mã đối soát đơn lẻ (Case 3)
        val matchingSplit = unpaidSplits.find { split ->
            val cleanSplitMemo = StringUtils.removeVietnameseAccents(split.memoCode).uppercase(Locale.ROOT)
            cleanSplitMemo.isNotBlank() && cleanText.contains(cleanSplitMemo)
        }
        if (matchingSplit != null) {
            return handleSingleDebtRepayment(origin, matchingSplit, parsed, walletToUse, packageName, currentTime)
        }

        // 2. Khớp mã đối soát gộp: NP <TÊN_NGƯỜI_NỢ> (Case 4)
        val matchedBulk = unpaidSplits
            .map { it.debtorName }
            .distinct()
            .firstNotNullOfOrNull { debtor ->
                val sanitized = debtor.filter { it.isLetterOrDigit() || it.isWhitespace() }.trim().uppercase(Locale.ROOT)
                val cleanMemo = StringUtils.removeVietnameseAccents("NP $sanitized").uppercase(Locale.ROOT)
                if (sanitized.isNotEmpty() && cleanText.contains(cleanMemo)) debtor to cleanMemo else null
            } ?: return false

        return handleBulkDebtRepayment(
            origin, matchedBulk.first, matchedBulk.second, unpaidSplits, parsed, walletToUse, packageName, currentTime,
        )
    }

    private suspend fun handleSingleDebtRepayment(
        origin: LedgerAuthority.Permit,
        matchingSplit: BillSplit,
        parsed: ParsedNotification,
        walletToUse: Wallet,
        packageName: String,
        currentTime: Long,
    ): Boolean {
        if (parsed.amount.amountInCents < matchingSplit.amount.amountInCents) return false
        debugLog("Matched single debt repayment")
        val note = TransactionNotePolicy.truncate(
            getString(R.string.notif_debt_repayment_note, matchingSplit.debtorName, matchingSplit.memoCode),
        )
        persistDebtRepayment(
            origin, listOf(matchingSplit.id), matchingSplit.transactionId, note, parsed, walletToUse, packageName, currentTime,
        ) ?: return true

        val currentUnpaidSplits = billSplitRepository.observeUnpaid().firstOrNull() ?: emptyList()
        val debtorRemainingDebt = currentUnpaidSplits
            .filter { it.debtorName == matchingSplit.debtorName }
            .sumOf { it.amount.amountInCents }

        showDebtRepaymentSingleNotification(
            origin, matchingSplit.debtorName, parsed.amount.amountInCents, debtorRemainingDebt, walletToUse.name,
        )
        return true
    }

    private suspend fun handleBulkDebtRepayment(
        origin: LedgerAuthority.Permit,
        matchedDebtor: String,
        bulkMemoCode: String,
        unpaidSplits: List<BillSplit>,
        parsed: ParsedNotification,
        walletToUse: Wallet,
        packageName: String,
        currentTime: Long,
    ): Boolean {
        val debtorSplits = unpaidSplits.filter { it.debtorName == matchedDebtor }
        val expectedTotalCents = debtorSplits.sumOf { it.amount.amountInCents }
        if (debtorSplits.isEmpty() || parsed.amount.amountInCents < expectedTotalCents) return false
        debugLog("Matched bulk debt repayment")
        val note = TransactionNotePolicy.truncate(
            getString(R.string.notif_debt_repayment_bulk_note, matchedDebtor, debtorSplits.size, bulkMemoCode),
        )
        persistDebtRepayment(
            origin, debtorSplits.map { it.id }, debtorSplits.first().transactionId, note, parsed, walletToUse, packageName, currentTime,
        ) ?: return true

        showDebtRepaymentBulkNotification(origin, matchedDebtor, parsed.amount.amountInCents, debtorSplits.size, walletToUse.name)
        return true
    }

    private suspend fun persistDebtRepayment(
        origin: LedgerAuthority.Permit,
        splitIds: List<Long>,
        parentTransactionId: Long,
        note: String,
        parsed: ParsedNotification,
        walletToUse: Wallet,
        packageName: String,
        currentTime: Long,
    ): Long? {
        val parentTx = transactionRepository.getById(parentTransactionId)
        val now = Clock.System.now()
        val refundTx = Transaction(
            id = 0L,
            amount = parsed.amount,
            type = TransactionType.INCOME,
            category = parentTx?.category ?: Category.DEFAULT_INCOME,
            note = note,
            occurredAt = now,
            walletId = walletToUse.id,
            isAutoCapture = true,
        )
        val savedTxId = try {
            billSplitRepository.markSplitsPaidAtomically(splitIds, now) {
                addTransaction.invokeInTransaction(refundTx)
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            debugLog("Failed to record debt repayment")
            showErrorNotification(getString(R.string.error_record_debt_payment), getString(R.string.error_sqlite_domain), origin)
            return null
        } ?: return null

        addTransaction.scheduleSharedSyncIfNeeded(walletToUse)
        if (savedTxId > 0L) {
            pendingTransferCache[savedTxId] = PendingTransfer(
                parsed.amount.amountInCents, parsed.type, currentTime, savedTxId, packageName, walletToUse.id, origin,
            )
        }
        return savedTxId
    }

    private suspend fun saveStandardAutoTransaction(
        origin: LedgerAuthority.Permit,
        parsed: ParsedNotification,
        walletToUse: Wallet,
        packageName: String,
        currentTime: Long,
    ) {
        val category = suggestCategoryUseCase.suggest(
            parsed.note,
            parsed.type == TransactionType.INCOME,
        )
        val transaction = Transaction(
            id = 0L,
            amount = parsed.amount,
            type = parsed.type,
            category = category,
            note = parsed.note,
            occurredAt = Clock.System.now(),
            walletId = walletToUse.id,
            isAutoCapture = true,
            isInternalTransfer = false,
        )

        if (!isCaptureAllowed(packageName)) return
        val result = addTransaction(transaction)
        if (result.isSuccess) {
            val savedTxId = result.getOrNull() ?: 0L
            debugLog("Transaction saved")
            if (savedTxId > 0L) {
                pendingTransferCache[savedTxId] = PendingTransfer(
                    amountCents = parsed.amount.amountInCents,
                    type = parsed.type,
                    timestamp = currentTime,
                    transactionId = savedTxId,
                    packageName = packageName,
                    walletId = walletToUse.id,
                    origin = origin,
                )
            }

            if (parsed.type == TransactionType.INCOME) {
                showIncomeNotification(
                    origin = origin,
                    walletName = walletToUse.name,
                    amountCents = parsed.amount.amountInCents,
                    note = parsed.note,
                )
            } else {
                val emoji = NotificationClassifier.getCategoryEmoji(category.id)
                showExpenseNotification(
                    origin = origin,
                    walletName = walletToUse.name,
                    amountCents = parsed.amount.amountInCents,
                    note = parsed.note,
                    categoryName = category.localizedName(this@NotePayNotificationListenerService),
                    categoryEmoji = emoji,
                )
                checkBudgetAlert(origin)
                checkSubscriptionDetection(origin, transaction)
            }
        } else {
            debugLog("Transaction save failed")
            showErrorNotification(getString(R.string.error_record_transaction), getString(R.string.error_sqlite_domain), origin)
        }
    }

    private suspend fun reserveNotificationKey(dedupeKey: String): Boolean =
        reserveDurableNotificationKey(
            dedupeKey = dedupeKey,
            processedKeys = processedNotificationKeys,
            captureStore = if (::notificationCaptureStore.isInitialized) notificationCaptureStore else null,
        )
    private fun debugLog(message: String) {
        if (BuildConfig.DEBUG) android.util.Log.d("NotePayNotif", message)
    }

    private fun isCaptureAllowed(packageName: String): Boolean =
        settingsLoaded &&
            autoCaptureEnabled &&
            KnownBankApps.isSupported(packageName) &&
            packageName in enabledPackages

    override fun onDestroy() {
        super.onDestroy()
        isConnected = false
        job.cancel()
    }

    private fun isPotentiallyTransaction(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        val lower = text.lowercase(Locale.ROOT)
        return lower.contains("vnd") || 
               lower.contains("đ") || 
               lower.contains("giao dich") || 
               lower.contains("gd") || 
               lower.contains("ps:") ||
               lower.contains("chuyen") ||
               lower.contains("nhan") ||
               lower.contains("so du") ||
               lower.contains("+") ||
               lower.contains("-")
    }

    private suspend fun checkBudgetAlert(origin: LedgerAuthority.Permit) {
        if (monthlyBudgetCents <= 0L) return

        val zone = TimeZone.currentSystemDefault()
        val now = Clock.System.now().toLocalDateTime(zone)
        val transactions = transactionRepository.observeByMonth(now.year, now.month.number).firstOrNull() ?: emptyList()
        
        val totalSpentCents = transactions
            .filter { it.type == TransactionType.EXPENSE && !it.isInternalTransfer }
            .sumOf { it.amount.amountInCents }

        if (totalSpentCents >= monthlyBudgetCents) {
            val percentUsed = (totalSpentCents * 100 / monthlyBudgetCents).toInt()
            showBudgetAlertNotification(
                origin = origin,
                spentCents = totalSpentCents,
                budgetCents = monthlyBudgetCents,
                percentUsed = percentUsed,
                isLimitExceeded = true
            )
        } else if (totalSpentCents >= (monthlyBudgetCents * 80 / 100)) {
            val percentUsed = (totalSpentCents * 100 / monthlyBudgetCents).toInt()
            showBudgetAlertNotification(
                origin = origin,
                spentCents = totalSpentCents,
                budgetCents = monthlyBudgetCents,
                percentUsed = percentUsed,
                isLimitExceeded = false
            )
        }
    }

    private suspend fun checkSubscriptionDetection(origin: LedgerAuthority.Permit, transaction: Transaction) {
        val subscriptions = subscriptionRepository.observeAll().firstOrNull() ?: emptyList()
        
        val isAlreadySubscribed = subscriptions.any {
            it.name.contains(transaction.note, ignoreCase = true) || 
            transaction.note.contains(it.name, ignoreCase = true)
        }
        if (isAlreadySubscribed) return

        val zone = TimeZone.currentSystemDefault()
        val now = Clock.System.now()
        val fromInstant = now - 32.days
        val toInstant = now - 28.days

        val similarTxList = transactionRepository.findRecentSimilar(
            noteKeyword = transaction.note,
            fromMillis = fromInstant.toEpochMilliseconds(),
            toMillis = toInstant.toEpochMilliseconds()
        )

        val similarTx = similarTxList.firstOrNull {
            val diff = kotlin.math.abs(it.amount.amountInCents - transaction.amount.amountInCents)
            diff <= (transaction.amount.amountInCents * 10 / 100)
        }

        if (similarTx != null) {
            showSubscriptionDetectedNotification(
                origin = origin,
                name = transaction.note,
                amountCents = transaction.amount.amountInCents
            )
        }
    }
}

private fun isMatchingPendingTransfer(
    pending: NotePayNotificationListenerService.PendingTransfer,
    parsed: ParsedNotification,
    walletToUse: Wallet,
    currentTime: Long,
): Boolean {
    if (pending.amountCents != parsed.amount.amountInCents) return false
    if (pending.type == parsed.type) return false
    if (pending.packageName == parsed.sourcePackage) return false
    if (pending.walletId != 0L && pending.walletId == walletToUse.id) return false
    return (currentTime - pending.timestamp) < NotePayNotificationListenerService.TRANSFER_MATCH_WINDOW_MILLIS
}

private suspend fun reserveDurableNotificationKey(
    dedupeKey: String,
    processedKeys: ConcurrentHashMap<String, Long>,
    captureStore: NotificationCaptureStore?,
): Boolean {
    if (dedupeKey.isBlank()) return false
    val now = System.currentTimeMillis()
    processedKeys.entries.removeIf {
        now - it.value > NotePayNotificationListenerService.NOTIFICATION_DEDUP_WINDOW_MILLIS
    }
    if (processedKeys.putIfAbsent(dedupeKey, now) != null) return false
    if (captureStore == null) return true
    return try {
        captureStore.tryReserveDedupeKey(dedupeKey)
    } catch (cancelled: CancellationException) {
        processedKeys.remove(dedupeKey, now)
        throw cancelled
    }
}

