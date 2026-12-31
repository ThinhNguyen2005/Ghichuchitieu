package com.notepay.data.local.recovery

import android.content.Context
import android.net.Uri
import com.notepay.R
import com.notepay.data.local.LedgerAuthority
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.ScopedReportLedger
import com.notepay.domain.model.LocalDebtReviewMetadata
import com.notepay.di.IoDispatcher
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlin.time.Clock

/** Explicit non-restorable review summary. Not a normal report, backup or account history export. */
class LocalDebtReviewExporter @Inject constructor(
    private val database: NotePayDatabase,
    private val ledger: ScopedReportLedger,
    @param:ApplicationContext private val context: Context,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    internal class Ticket(
        val origin: LedgerAuthority.Permit,
        val metadata: LocalDebtReviewMetadata,
        val asOf: String,
    ) {
        val consumed = AtomicBoolean(false)
    }

    internal suspend fun capture(origin: LedgerAuthority.Permit): Ticket = withContext(ioDispatcher) {
        ledger.publish(origin) {
            val metadata = database.scopedLedgerDao().getLocalDebtReviewMetadata()
            require(metadata.isBounded())
            require(metadata.hasExportableCounts) { "No local or unknown review counts" }
            Ticket(origin, metadata, Clock.System.now().toString())
        }
    }

    internal suspend fun write(ticket: Ticket, destination: Uri): LocalDebtReviewExportResult = withContext(ioDispatcher) {
        if (!ticket.consumed.compareAndSet(false, true)) return@withContext LocalDebtReviewExportResult.Refused
        var destinationAttempted = false
        try {
            ledger.publish(ticket.origin) {
                // One SQLite query; no nested Room/authority transaction inside the publication fence.
                val current = database.scopedLedgerDao().getLocalDebtReviewMetadata()
                if (current != ticket.metadata) return@publish LocalDebtReviewExportResult.Refused
                val bytes = report(ticket).toByteArray(Charsets.UTF_8)
                try {
                    require(bytes.size <= MAX_REPORT_BYTES)
                    // Opening a selected SAF document may already truncate it, even if the
                    // provider subsequently throws. Never guarantee deletion or rollback.
                    destinationAttempted = true
                    val stream = checkNotNull(context.contentResolver.openOutputStream(destination, "wt"))
                    stream.use { it.write(bytes) }
                    verifyReadBack(destination, bytes)
                } finally {
                    bytes.fill(0)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (destinationAttempted) LocalDebtReviewExportResult.PossiblePartial
            else if (!ledger.isCurrent(ticket.origin)) LocalDebtReviewExportResult.Refused
            else LocalDebtReviewExportResult.Failed
        }
    }

    private fun report(ticket: Ticket): String = listOf(
        context.getString(R.string.debt_review_export_title),
        context.getString(R.string.debt_review_export_warning),
        context.getString(R.string.debt_review_export_as_of, ticket.asOf),
        context.getString(R.string.debt_review_export_local_counts, ticket.metadata.localReviewDebts, ticket.metadata.localReviewPayments),
        context.getString(R.string.debt_review_export_unknown_counts, ticket.metadata.unknownDebts, ticket.metadata.unknownPayments),
        context.getString(R.string.debt_review_export_account_unavailable),
    ).joinToString("\n", postfix = "\n")

    private fun verifyReadBack(destination: Uri, bytes: ByteArray): LocalDebtReviewExportResult = try {
        val input = context.contentResolver.openInputStream(destination)
        if (input == null) LocalDebtReviewExportResult.WrittenNotVerified
        else if (input.use { it.matchesExactly(bytes) }) LocalDebtReviewExportResult.Verified
        else LocalDebtReviewExportResult.PossiblePartial
    } catch (_: IOException) {
        LocalDebtReviewExportResult.WrittenNotVerified
    } catch (_: SecurityException) {
        LocalDebtReviewExportResult.WrittenNotVerified
    }

    private fun InputStream.matchesExactly(expected: ByteArray): Boolean {
        val buffer = ByteArray(256)
        var offset = 0
        while (offset < expected.size) {
            val read = read(buffer, 0, minOf(buffer.size, expected.size - offset))
            if (read <= 0) return false
            for (index in 0 until read) if (buffer[index] != expected[offset + index]) return false
            offset += read
        }
        return read() == -1
    }

    companion object {
        private const val MAX_REPORT_BYTES = 16 * 1024
    }
}

enum class LocalDebtReviewExportResult {
    Verified, WrittenNotVerified, Refused, Failed, PossiblePartial, Cancelled,
}
