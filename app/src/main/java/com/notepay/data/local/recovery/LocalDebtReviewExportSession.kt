package com.notepay.data.local.recovery

import android.net.Uri
import com.notepay.data.local.LedgerAuthority
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException

/** One picker grant in memory, including exact request identity. */
internal class LocalDebtReviewExportSession(
    private val exporter: LocalDebtReviewExporter,
) {
    private class Pending(val id: String, val ticket: LocalDebtReviewExporter.Ticket) {
        val launched = AtomicBoolean(false)
    }

    private val request = AtomicReference<Any?>(null)

    suspend fun begin(origin: LedgerAuthority.Permit): String? {
        val preparing = Any()
        if (!request.compareAndSet(null, preparing)) return null
        return try {
            val pending = Pending(UUID.randomUUID().toString(), exporter.capture(origin))
            pending.id.takeIf { request.compareAndSet(preparing, pending) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } finally {
            request.compareAndSet(preparing, null)
        }
    }

    fun claimLaunch(id: String): Boolean {
        val pending = request.get() as? Pending ?: return false
        return pending.id == id && pending.launched.compareAndSet(false, true) && request.get() === pending
    }

    fun cancel(id: String) {
        val pending = request.get() as? Pending ?: return
        if (pending.id == id) request.compareAndSet(pending, null)
    }

    suspend fun complete(id: String, destination: Uri?): LocalDebtReviewExportResult {
        val pending = request.get() as? Pending ?: return LocalDebtReviewExportResult.Refused
        if (pending.id != id || !pending.launched.get()) return LocalDebtReviewExportResult.Refused
        val writing = Any()
        if (!request.compareAndSet(pending, writing)) return LocalDebtReviewExportResult.Refused
        return try {
            if (destination == null) LocalDebtReviewExportResult.Cancelled else exporter.write(pending.ticket, destination)
        } finally {
            request.compareAndSet(writing, null)
        }
    }
}
