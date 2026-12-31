package com.notepay.data.backup

import org.json.JSONObject

/**
 * Integration boundary owned by the single process-wide owner/ledger actor fence.
 * No production binding is intentionally supplied in this slice.
 *
 * restoreExclusive closes read/write/publication admission, drains/cancels old
 * publishers/workers, and stays closed if the durable ledger phase is not IDLE.
 * It must not acquire a global fence while already inside a Room transaction.
 * localPortableRead serializes export against restore and rejects re-entry while pending.
 */
interface RestoreAdmission {
    suspend fun <T> restoreExclusive(block: suspend () -> T): T
    suspend fun <T> localPortableRead(block: suspend () -> T): T
}

/**
 * The production implementation must verify durable language mirror and await
 * WorkManager schedule/cancel acknowledgements. It must not run a financial actor.
 * Widget publication happens only after the ledger fence safely reopens.
 *
 * Existing best-effort LocaleHelper/ReminderScheduler wrappers are NOT sufficient
 * to acknowledge success. No no-op production implementation is allowed.
 */
interface RestorePlatformReconciler {
    suspend fun reconcile(preferences: JSONObject?)
}
