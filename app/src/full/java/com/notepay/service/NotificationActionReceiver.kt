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
    ): Boolean? {
        if (!databaseReadiness.ensureReady()) return null
        val operationId = pending.id
        if (addTransaction.isAutoCaptureSaved(operationId)) return true
        if (!approved) return false

        val category = suggestCategoryUseCase.suggest(
            pending.note,
            pending.type == TransactionType.INCOME,
        )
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
        return addTransaction.addPendingAutoCapture(transaction).isSuccess.takeIf { it }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notificationId = intent.getIntExtra("notification_id", -1)

        when (intent.action) {
            "com.notepay.ACTION_SAVE_TRANSACTION" -> {
                val pendingId = intent.getStringExtra("pending_id")
                if (!pendingId.isNullOrBlank()) {
                    handlePendingDecision(context, notificationManager, notificationId, pendingId, approved = true)
                    return
                }
                val amountCents = intent.getLongExtra("amount_cents", 0L)
                val typeStr = intent.getStringExtra("type") ?: return
                val note = intent.getStringExtra("note") ?: ""
                val walletId = intent.getLongExtra("wallet_id", -1L)

                if (walletId == -1L || amountCents == 0L) return

                // valueOf() ném IllegalArgumentException nếu intent mang giá trị lạ; ném từ
                // onReceive sẽ làm crash app nên phải chặn tại đây.
                val type = runCatching { TransactionType.valueOf(typeStr) }.getOrNull() ?: return
                val category = suggestCategoryUseCase.suggest(note, type == TransactionType.INCOME)

                val transaction = Transaction(
                    id = 0L,
                    amount = Money(amountCents),
                    type = type,
                    category = category,
                    note = note,
                    occurredAt = Clock.System.now(),
                    walletId = walletId,
                    isAutoCapture = true
                )

                // goAsync() giữ process sống tới khi ghi xong. Không có nó, Android được phép
                // kill process ngay sau onReceive và giao dịch có thể không bao giờ vào DB.
                val pendingResult = goAsync()
                receiverScope.launch {
                    try {
                        if (withTimeoutOrNull(STORAGE_PROBE_TIMEOUT_MILLIS) { databaseReadiness.ensureReady() } != true) {
                            showStatus(context, notificationManager, notificationId, context.getString(R.string.storage_capture_paused))
                            return@launch
                        }
                        val result = try {
                            withTimeout(GO_ASYNC_TIMEOUT_MILLIS) {
                                suspendRunCatching { addTransaction(transaction) }.getOrNull()
                            }
                        } catch (_: TimeoutCancellationException) {
                            null
                        }
                        if (result?.isSuccess == true) {
                            showStatus(context, notificationManager, notificationId, context.getString(R.string.autocapture_save_success))
                        } else {
                            showStatus(context, notificationManager, notificationId, context.getString(R.string.autocapture_save_error))
                        }
                        if (notificationId != -1) {
                            notificationManager.cancel(notificationId)
                        }
                    } finally {
                        pendingResult.finish()
                    }
                }
            }
            "com.notepay.ACTION_IGNORE_TRANSACTION" -> {
                val pendingId = intent.getStringExtra("pending_id")
                if (!pendingId.isNullOrBlank()) {
                    handlePendingDecision(context, notificationManager, notificationId, pendingId, approved = false)
                    return
                }
                if (notificationId != -1) {
                    notificationManager.cancel(notificationId)
                }
            }
            "com.notepay.ACTION_ADD_SUBSCRIPTION" -> {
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
                    isActive = true
                )

                val pendingResult = goAsync()
                receiverScope.launch {
                    try {
                        if (withTimeoutOrNull(STORAGE_PROBE_TIMEOUT_MILLIS) { databaseReadiness.ensureReady() } != true) {
                            showStatus(context, notificationManager, notificationId, context.getString(R.string.storage_capture_paused))
                            return@launch
                        }
                        val result = try {
                            withTimeout(GO_ASYNC_TIMEOUT_MILLIS) {
                                suspendRunCatching { subscriptionRepository.upsert(subscription) }
                            }
                        } catch (_: TimeoutCancellationException) {
                            Result.failure(IllegalStateException("Subscription save timed out"))
                        }
                        if (result.isSuccess) {
                            showStatus(
                                context,
                                notificationManager,
                                notificationId,
                                context.getString(R.string.autocapture_subscription_success),
                            )
                        } else {
                            showStatus(
                                context,
                                notificationManager,
                                notificationId,
                                context.getString(R.string.autocapture_subscription_error),
                            )
                        }
                        if (notificationId != -1) {
                            notificationManager.cancel(notificationId)
                        }
                    } finally {
                        pendingResult.finish()
                    }
                }
            }
            "com.notepay.ACTION_IGNORE_SUBSCRIPTION" -> {
                if (notificationId != -1) {
                    notificationManager.cancel(notificationId)
                }
            }
        }
    }

    private fun handlePendingDecision(
        context: Context,
        notificationManager: NotificationManager,
        notificationId: Int,
        pendingId: String,
        approved: Boolean,
    ) {
        val pendingResult = goAsync()
        receiverScope.launch {
            try {
                if (withTimeoutOrNull(STORAGE_PROBE_TIMEOUT_MILLIS) { databaseReadiness.ensureReady() } != true) {
                    showStatus(context, notificationManager, notificationId, context.getString(R.string.storage_capture_paused))
                    return@launch
                }
                val decisionResult = try {
                    withTimeout(GO_ASYNC_TIMEOUT_MILLIS) {
                        suspendRunCatching {
                            notificationCaptureStore.processPendingDecision(pendingId) { pending ->
                                resolvePendingDecision(pending, approved)
                            }
                        }
                    }
                } catch (_: TimeoutCancellationException) {
                    showStatus(context, notificationManager, notificationId, context.getString(R.string.autocapture_save_error))
                    return@launch
                }
                val decision = decisionResult.getOrNull()
                if (decisionResult.isFailure) {
                    showStatus(context, notificationManager, notificationId, context.getString(R.string.autocapture_save_error))
                    return@launch
                }
                if (decision == null) {
                    if (notificationId != -1) notificationManager.cancel(notificationId)
                    return@launch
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
                        showStatus(context, notificationManager, notificationId, context.getString(R.string.autocapture_save_error))
                    }
                }
            } finally {
                pendingResult.finish()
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

