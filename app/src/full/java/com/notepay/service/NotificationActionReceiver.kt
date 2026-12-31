package com.notepay.service

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.notepay.R
import com.notepay.core.common.suspendRunCatching
import com.notepay.core.platform.notification.NotificationHelper
import com.notepay.data.local.DatabaseReadiness
import com.notepay.data.local.LedgerAuthority
import kotlinx.coroutines.CancellationException
import com.notepay.data.datastore.NotificationCaptureStore
import com.notepay.data.datastore.PendingBankNotification
import com.notepay.domain.money.Money
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.usecase.AddTransactionUseCase
import com.notepay.domain.usecase.SuggestCategoryUseCase
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant
import javax.inject.Inject

@AndroidEntryPoint
class NotificationActionReceiver : BroadcastReceiver() {

    @Inject
    lateinit var databaseReadiness: DatabaseReadiness

    @Inject lateinit var ledgerAuthority: LedgerAuthority

    @Inject
    lateinit var addTransaction: AddTransactionUseCase

    @Inject
    lateinit var suggestCategoryUseCase: SuggestCategoryUseCase

    @Inject
    lateinit var subscriptionRepository: com.notepay.domain.repository.SubscriptionRepository

    @Inject
    lateinit var notificationCaptureStore: NotificationCaptureStore

    private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun showStatus(
        context: Context,
        notificationManager: NotificationManager,
        notificationId: Int,
        message: String,
    ) {
        val statusId = if (notificationId == -1) STATUS_NOTIFICATION_ID else notificationId xor Int.MIN_VALUE
        val notification = NotificationHelper.applyFinancialPrivacy(
            context = context,
            channelId = NotePayNotificationListenerService.CHANNEL_ID,
            builder = NotificationCompat.Builder(context, NotePayNotificationListenerService.CHANNEL_ID)
                .setContentTitle(context.getString(R.string.notif_channel_auto_capture_name))
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setSmallIcon(R.drawable.ic_notification)
                .setSilent(true)
                .setAutoCancel(true)
                .setTimeoutAfter(STATUS_NOTIFICATION_TIMEOUT_MILLIS),
        ).build()
        try {
            notificationManager.notify(statusId, notification)
        } catch (_: SecurityException) {
            // Notification permission may be denied; the action itself still completes.
        }
    }

    internal suspend fun resolvePendingDecision(
        pending: PendingBankNotification,
        approved: Boolean,
        ingress: LedgerAuthority.Permit? = pending.ledgerEpoch?.let {
            ledgerAuthority.permitForOrigin(it, pending.originAccountScope)
        },
    ): Boolean? {
        if (!databaseReadiness.ensureReady()) return null
        if (ingress == null) return null
        if (pending.ledgerEpoch != ingress.epoch ||
            pending.originAccountScope != ingress.accountScope ||
            ledgerAuthority.permit.value !== ingress
        ) return null
        return ledgerAuthority.withOrigin(ingress) {
            // Validate the origin before checking an operation receipt or numeric wallet ID.
            val operationId = pending.id
            if (addTransaction.isAutoCaptureSaved(operationId)) return@withOrigin true
            if (!approved) return@withOrigin false
            val category = suggestCategoryUseCase.suggest(pending.note, pending.type == TransactionType.INCOME)
            val transaction = Transaction(
                id = 0L,
                amount = Money(pending.amountCents),
                type = pending.type,
                category = category,
                note = pending.note,
                occurredAt = Instant.fromEpochMilliseconds(pending.createdAtMillis),
                walletId = pending.walletId,
                isAutoCapture = true,
                operationId = operationId,
            )
            addTransaction.addPendingAutoCapture(transaction).isSuccess.takeIf { it }
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notificationId = intent.getIntExtra("notification_id", -1)

        val origin = intent.getStringExtra("ledger_epoch")?.let {
            ledgerAuthority.permitForOrigin(it, intent.getStringExtra("origin_account_scope"))
        }
        if (intent.action != "com.notepay.ACTION_IGNORE_SUBSCRIPTION" && origin == null) {
            showStatus(context, notificationManager, notificationId, context.getString(R.string.autocapture_stale_origin))
            return
        }
        when (intent.action) {
            "com.notepay.ACTION_SAVE_TRANSACTION" -> handleSaveTransaction(context, notificationManager, notificationId, intent, checkNotNull(origin))
            "com.notepay.ACTION_IGNORE_TRANSACTION" -> {
                val pendingId = intent.getStringExtra("pending_id")
                if (!pendingId.isNullOrBlank()) {
                    handlePendingDecision(context, notificationManager, notificationId, pendingId, approved = false, origin = checkNotNull(origin))
                } else if (notificationId != -1) {
                    notificationManager.cancel(notificationId)
                }
            }
            "com.notepay.ACTION_ADD_SUBSCRIPTION" -> handleAddSubscription(context, notificationManager, notificationId, intent, checkNotNull(origin))
            "com.notepay.ACTION_IGNORE_SUBSCRIPTION" -> {
                if (notificationId != -1) notificationManager.cancel(notificationId)
            }
        }
    }

    private fun handleSaveTransaction(
        context: Context,
        notificationManager: NotificationManager,
        notificationId: Int,
        intent: Intent,
        origin: LedgerAuthority.Permit,
    ) {
        val id = intent.getStringExtra("pending_id")
        if (!id.isNullOrBlank()) {
            handlePendingDecision(context, notificationManager, notificationId, id, approved = true, origin = origin)
        } else {
            // Old raw amount/ID broadcasts have no durable capture identity.
            showStatus(context, notificationManager, notificationId, context.getString(R.string.autocapture_stale_origin))
        }
    }

    private fun handleAddSubscription(
        context: Context,
        notificationManager: NotificationManager,
        notificationId: Int,
        intent: Intent,
        origin: LedgerAuthority.Permit,
    ) {
        val name = intent.getStringExtra("name") ?: return
        val amountCents = intent.getLongExtra("amount_cents", 0L)
        if (name.isBlank() || amountCents <= 0L) return
        val subscription = com.notepay.domain.model.Subscription(
            id = 0L,
            name = name,
            amount = Money(amountCents),
            category = "subscription",
            nextDueDate = Clock.System.now() + 30.days,
            repeatMonths = 1,
            remindDaysBefore = 1,
            note = context.getString(R.string.autocapture_subscription_default_note),
            isActive = true,
        )
        launchStorageAction(context, notificationManager, notificationId, origin) {
            val result = try {
                withTimeout(GO_ASYNC_TIMEOUT_MILLIS) {
                    suspendRunCatching { subscriptionRepository.upsert(subscription) }
                }
            } catch (_: TimeoutCancellationException) {
                Result.failure(IllegalStateException("Subscription save timed out"))
            }
            if (ledgerAuthority.permit.value !== origin) return@launchStorageAction
            val message = if (result.isSuccess) R.string.autocapture_subscription_success else R.string.autocapture_subscription_error
            showStatus(context, notificationManager, notificationId, context.getString(message))
            if (notificationId != -1) notificationManager.cancel(notificationId)
        }
    }

    /**
     * Own the broadcast async lifetime exactly once. Unavailable storage leaves
     * the original pending notification intact and does not execute the action.
     */
    private fun launchStorageAction(
        context: Context,
        notificationManager: NotificationManager,
        notificationId: Int,
        origin: LedgerAuthority.Permit,
        action: suspend () -> Unit,
    ) {
        val pendingResult = goAsync()
        receiverScope.launch {
            try {
                if (withTimeoutOrNull(STORAGE_PROBE_TIMEOUT_MILLIS) { databaseReadiness.ensureReady() } != true) {
                    showStatus(context, notificationManager, notificationId, context.getString(R.string.storage_capture_paused))
                    return@launch
                }
                if (ledgerAuthority.permit.value !== origin) return@launch
                ledgerAuthority.withOrigin(origin) { action() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                showStatus(context, notificationManager, notificationId, context.getString(R.string.autocapture_stale_origin))
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun handlePendingDecision(
        context: Context,
        notificationManager: NotificationManager,
        notificationId: Int,
        pendingId: String,
        approved: Boolean,
        origin: LedgerAuthority.Permit,
    ) {
        launchStorageAction(context, notificationManager, notificationId, origin) {
            val decisionResult = try {
                withTimeout(GO_ASYNC_TIMEOUT_MILLIS) {
                    suspendRunCatching {
                        notificationCaptureStore.processPendingDecision(pendingId, stillCurrent = { ledgerAuthority.permit.value === origin }) { pending ->
                            resolvePendingDecision(pending, approved, origin)
                        }
                    }
                }
            } catch (_: TimeoutCancellationException) {
                showStatus(context, notificationManager, notificationId, context.getString(R.string.autocapture_save_error))
                return@launchStorageAction
            }
            if (ledgerAuthority.permit.value !== origin) return@launchStorageAction
            val decision = decisionResult.getOrNull()
            if (decisionResult.isFailure) {
                showStatus(context, notificationManager, notificationId, context.getString(R.string.autocapture_save_error))
                return@launchStorageAction
            }
            if (decision == null) {
                if (notificationId != -1) notificationManager.cancel(notificationId)
                return@launchStorageAction
            }
            when (decision.approved) {
                true -> {
                    showStatus(context, notificationManager, notificationId, context.getString(R.string.autocapture_pending_confirmed))
                    if (notificationId != -1) notificationManager.cancel(notificationId)
                }
                false -> {
                    showStatus(context, notificationManager, notificationId, context.getString(R.string.autocapture_pending_ignored))
                    if (notificationId != -1) notificationManager.cancel(notificationId)
                }
                null -> {
                    val message = if (decision.pending.ledgerEpoch != origin.epoch ||
                        decision.pending.originAccountScope != origin.accountScope) R.string.autocapture_stale_origin
                    else R.string.autocapture_save_error
                    showStatus(context, notificationManager, notificationId, context.getString(message))
                }
            }
        }
    }


    private companion object {
        const val STORAGE_PROBE_TIMEOUT_MILLIS = 1_000L
        const val GO_ASYNC_TIMEOUT_MILLIS = 8_000L
        const val STATUS_NOTIFICATION_ID = 900_001
        const val STATUS_NOTIFICATION_TIMEOUT_MILLIS = 5_000L
    }
}

