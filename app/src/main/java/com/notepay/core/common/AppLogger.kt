package com.notepay.core.common

import android.util.Log
import com.notepay.BuildConfig

/** Fixed, local diagnostic codes. Never add values derived from users, providers or Throwables. */
internal enum class DiagnosticEvent(val releaseError: Boolean = false) {
    BACKGROUND_SCHEDULE_FAILED(releaseError = true),
    AI_CLOUD_FALLBACK(releaseError = true),
    NAVIGATION_ROUTE_REJECTED,
    SESSION_DECRYPT_FAILED,
    SESSION_DECODE_FAILED,
    AUTH_BRIDGE_FAILED,
    AUTH_REAUTH_REQUIRED(releaseError = true),
    AUTH_CANCELLED,
    AUTH_NO_CREDENTIAL(releaseError = true),
    AUTH_CREDENTIAL_FAILED(releaseError = true),
    AUTH_UNAVAILABLE(releaseError = true),
    AUTH_CREDENTIAL_REJECTED(releaseError = true),
    AUTH_NETWORK_FAILED(releaseError = true),
    AUTH_SIGN_IN_FAILED(releaseError = true),
    AUTH_CREDENTIAL_CLEAR_FAILED,
    AUTH_SIGN_OUT_FAILED(releaseError = true),
    AUTH_TRY_ALL_ACCOUNTS,
    AUTH_TRY_EXPLICIT_SIGN_IN,
    CSV_WRITE_FAILED,
    CSV_PERMISSION_DENIED,
    BACKUP_EXPORT_FAILED,
    BACKUP_IMPORT_FAILED,
    SYNC_ONE_TIME_SCHEDULE_SKIPPED,
    SYNC_PERIODIC_SCHEDULE_SKIPPED,
    SUBSCRIPTION_SCHEDULE_FAILED,
    REMINDER_DAILY_SCHEDULE_FAILED,
    REMINDER_DAILY_CANCEL_FAILED,
    REMINDER_WEEKLY_SCHEDULE_FAILED,
    REMINDER_WEEKLY_CANCEL_FAILED,
    CAPTURE_REBIND_REQUESTED,
    CAPTURE_CONNECTED,
    CAPTURE_DISCONNECTED,
    CAPTURE_WALLET_SELECTED,
    CAPTURE_DEFAULT_WALLET,
    CAPTURE_TRANSFER_MATCHED,
    CAPTURE_REPAYMENT_MATCHED,
    CAPTURE_SAVED,
    CAPTURE_TRANSFER_LINK_FAILED(releaseError = true),
    CAPTURE_REPAYMENT_SAVE_FAILED(releaseError = true),
    CAPTURE_SAVE_FAILED,
}

/** Local logcat only; no Throwable overload, breadcrumbs, persistence or transport. */
internal object AppLogger {
    const val TAG = "NotePayDiagnostic"

    fun record(event: DiagnosticEvent) {
        if (event.releaseError) {
            Log.e(TAG, event.name)
        } else if (BuildConfig.DEBUG) {
            Log.i(TAG, event.name)
        }
    }
}
