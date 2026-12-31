package com.notepay.data.local.recovery

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.room.Room
import androidx.room.withTransaction
import com.google.common.truth.Truth.assertThat
import com.notepay.R
import com.notepay.data.local.LedgerAuthority
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.ScopedReportLedger
import com.notepay.data.local.entity.DebtEntity
import com.notepay.data.local.entity.DebtPaymentEntity
import com.notepay.data.mapper.TransactionMapper
import com.notepay.data.mapper.WalletMapper
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlin.test.assertFailsWith
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Real Room and actual ContentResolver file/provider boundary. No hosted or physical SAF claim. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class LocalDebtReviewExportTest {
    private lateinit var db: NotePayDatabase
    private lateinit var authority: LedgerAuthority
    private lateinit var exporter: LocalDebtReviewExporter
    private lateinit var context: Context
    private lateinit var root: File
    private val a = UUID.fromString("11111111-1111-4111-8111-111111111111")
    private val b = UUID.fromString("22222222-2222-4222-8222-222222222222")

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        root = File(context.cacheDir, "debt-review-${UUID.randomUUID()}").apply { mkdirs() }
        db = Room.inMemoryDatabaseBuilder(context, NotePayDatabase::class.java)
            .allowMainThreadQueries().addCallback(NotePayDatabase.LEDGER_CONTROL_CREATE_CALLBACK).build()
        authority = LedgerAuthority(db, Dispatchers.IO)
        exporter = LocalDebtReviewExporter(
            db, ScopedReportLedger(db, authority, TransactionMapper(), WalletMapper()), context, Dispatchers.IO,
        )
    }

    @After fun tearDown() {
        db.close()
        root.deleteRecursively()
    }

    @Test fun actualLocalReportContainsOnlyBoundedCountsAndReadBackMatches() = runTest {
        val origin = actor(a)
        seed()
        val ticket = exporter.capture(origin)
        assertThat(ticket.metadata.localReviewDebts).isEqualTo(1L)
        assertThat(ticket.metadata.localReviewPayments).isEqualTo(1L)
        assertThat(ticket.metadata.unknownDebts).isEqualTo(1L)
        assertThat(ticket.metadata.unknownPayments).isEqualTo(1L)
        val destination = File(root, "local-review.txt")
        assertThat(exporter.write(ticket, Uri.fromFile(destination))).isEqualTo(LocalDebtReviewExportResult.Verified)
        val saved = destination.readText()
        assertThat(saved).contains(context.getString(R.string.debt_review_export_local_counts, 1L, 1L))
        assertThat(saved).contains(context.getString(R.string.debt_review_export_unknown_counts, 1L, 1L))
        assertThat(saved).contains(context.getString(R.string.debt_review_export_warning))
        val second = File(root, "second.txt").apply { writeText("sentinel") }
        assertThat(exporter.write(ticket, Uri.fromFile(second))).isEqualTo(LocalDebtReviewExportResult.Refused)
        assertThat(second.readText()).isEqualTo("sentinel")
        for (hidden in listOf("PRIVATE_LOCAL", "PRIVATE_UNKNOWN", "PRIVATE_A", "PRIVATE_B", "PRIVATE_NOTE", a.toString(), b.toString(), "987654321234")) {
            assertThat(saved).doesNotContain(hidden)
        }
        assertThat(db.debtDao().getAllDebts()).hasSize(5)
        assertThat(db.debtDao().getAllPayments()).hasSize(4)
    }

    @Test fun oldPickerAccountOrRestoreEpochCannotWriteEvenIfCountsStillEqual() = runTest {
        val origin = actor(a)
        seed()
        val first = exporter.capture(origin)
        val file = File(root, "untouched.txt").apply { writeText("sentinel") }
        val secondOrigin = actor(b)
        assertThat(exporter.write(first, Uri.fromFile(file))).isEqualTo(LocalDebtReviewExportResult.Refused)
        assertThat(file.readText()).isEqualTo("sentinel")
        val second = exporter.capture(secondOrigin)
        val epoch = UUID.randomUUID().toString()
        val restoreId = UUID.randomUUID().toString()
        authority.withRestoreExclusive {
            db.withTransaction {
                check(db.ledgerControlDao().markLedgerCommitted(secondOrigin.epoch, epoch, restoreId, "{}") == 1)
                check(db.ledgerControlDao().markSettingsApplied(epoch, restoreId) == 1)
                check(db.ledgerControlDao().complete(epoch, restoreId) == 1)
            }
        }
        assertThat(authority.permit.value?.epoch).isEqualTo(epoch)
        assertThat(exporter.write(second, Uri.fromFile(file))).isEqualTo(LocalDebtReviewExportResult.Refused)
        assertThat(file.readText()).isEqualTo("sentinel")
        val fresh = exporter.capture(requireNotNull(authority.permit.value))
        assertThat(fresh.metadata).isEqualTo(second.metadata)
        assertThat(exporter.write(fresh, Uri.fromFile(file))).isEqualTo(LocalDebtReviewExportResult.Verified)
    }

    @Test fun changedAggregateAndCancelledOrDuplicatePickerDoNotWrite() = runTest {
        val origin = actor(a)
        seed()
        val session = LocalDebtReviewExportSession(exporter)
        val destination = File(root, "untouched.txt").apply { writeText("sentinel") }
        val first = requireNotNull(session.begin(origin))
        assertThat(session.begin(origin)).isNull()
        assertThat(session.claimLaunch(first)).isTrue()
        assertThat(session.claimLaunch(first)).isFalse()
        assertThat(session.complete(first, null)).isEqualTo(LocalDebtReviewExportResult.Cancelled)
        assertThat(session.complete(first, Uri.fromFile(destination))).isEqualTo(LocalDebtReviewExportResult.Refused)
        assertThat(destination.readText()).isEqualTo("sentinel")

        val disposed = requireNotNull(session.begin(origin))
        assertThat(session.claimLaunch(disposed)).isTrue()
        session.cancel(disposed)
        val fresh = requireNotNull(session.begin(origin))
        assertThat(session.claimLaunch(fresh)).isTrue()
        // Old picker callback and old disposal cannot consume the fresh grant.
        assertThat(session.complete(disposed, Uri.fromFile(destination))).isEqualTo(LocalDebtReviewExportResult.Refused)
        session.cancel(disposed)
        assertThat(destination.readText()).isEqualTo("sentinel")
        rawDebt("LOCAL", "SECOND_INVALID", 0L)
        assertThat(session.complete(fresh, Uri.fromFile(destination))).isEqualTo(LocalDebtReviewExportResult.Refused)
        assertThat(destination.readText()).isEqualTo("sentinel")
        val final = requireNotNull(session.begin(origin))
        assertThat(session.claimLaunch(final)).isTrue()
        // A process-recreated controller has no in-memory grant.
        val recreated = LocalDebtReviewExportSession(exporter)
        assertThat(recreated.complete(final, Uri.fromFile(destination))).isEqualTo(LocalDebtReviewExportResult.Refused)
        assertThat(destination.readText()).isEqualTo("sentinel")
        assertThat(session.complete(final, Uri.fromFile(destination))).isEqualTo(LocalDebtReviewExportResult.Verified)
    }

    @Test fun cancelledPublicationWhileFenceHeldCannotTouchDestination() = runTest {
        val origin = actor(a)
        seed()
        val session = LocalDebtReviewExportSession(exporter)
        val request = requireNotNull(session.begin(origin))
        assertThat(session.claimLaunch(request)).isTrue()
        val file = File(root, "unchanged.txt").apply { writeText("sentinel") }
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = async(Dispatchers.IO) {
            authority.withPortableReadExclusive { entered.complete(Unit); release.await() }
        }
        entered.await()
        val attempting = CompletableDeferred<Unit>()
        val write = async(Dispatchers.IO) {
            attempting.complete(Unit)
            session.complete(request, Uri.fromFile(file))
        }
        attempting.await()
        try {
            write.cancelAndJoin()
            assertThat(file.readText()).isEqualTo("sentinel")
        } finally {
            release.complete(Unit)
            holder.await()
        }
        val retry = requireNotNull(session.begin(origin))
        assertThat(session.claimLaunch(retry)).isTrue()
        assertThat(session.complete(retry, Uri.fromFile(file))).isEqualTo(LocalDebtReviewExportResult.Verified)
    }

    @Test fun failedDestinationAndUnavailableReadBackNeverClaimVerified() = runTest {
        val origin = actor(a)
        seed()
        val ticket = exporter.capture(origin)
        assertThat(exporter.write(ticket, Uri.fromFile(root))).isEqualTo(LocalDebtReviewExportResult.PossiblePartial)
        val backing = File(root, "provider.txt")
        val provider = Robolectric.setupContentProvider(WriteOnlyProvider::class.java, "test.local.debt.review")
        provider.target = backing
        val uri = Uri.parse("content://test.local.debt.review/document")
        val result = exporter.write(exporter.capture(origin), uri)
        // Prove actual provider write and denied read-back, rather than treating
        // a provider registration/open failure as an unverifiable successful write.
        assertThat(provider.writes).isEqualTo(1)
        assertThat(backing.readText()).contains(context.getString(R.string.debt_review_export_warning))
        assertThat(provider.deniedReads).isEqualTo(1)
        assertThat(result).isEqualTo(LocalDebtReviewExportResult.WrittenNotVerified)
    }

    @Test fun accountOnlyCannotExportButUnknownOnlyAggregateCanWithoutRawDetails() = runTest {
        val origin = actor(a)
        val owned = rawDebt("ACCOUNT:$a", "PRIVATE_ACCOUNT", 987654321234L)
        db.debtDao().insertPayment(DebtPaymentEntity(
            debtId = owned, amountCents = 987654321234L, paidAt = 10L, scopeKey = "ACCOUNT:$a",
        ))
        assertThat(db.scopedLedgerDao().observeLocalDebtReviewMetadata().first().hasExportableCounts).isFalse()
        assertFailsWith<IllegalArgumentException> { exporter.capture(origin) }

        val unknown = rawDebt("QUARANTINE", "PRIVATE_UNKNOWN_ONLY", 987654321234L)
        db.debtDao().insertPayment(DebtPaymentEntity(
            debtId = unknown, amountCents = 987654321234L, paidAt = 10L, scopeKey = "QUARANTINE",
        ))
        val metadata = db.scopedLedgerDao().observeLocalDebtReviewMetadata().first()
        assertThat(metadata.localReviewDebts).isEqualTo(0L)
        assertThat(metadata.unknownDebts).isEqualTo(1L)
        assertThat(metadata.unknownPayments).isEqualTo(1L)
        assertThat(metadata.hasExportableCounts).isTrue()
        val file = File(root, "unknown-counts.txt")
        assertThat(exporter.write(exporter.capture(origin), Uri.fromFile(file))).isEqualTo(LocalDebtReviewExportResult.Verified)
        assertThat(file.readText()).contains(context.getString(R.string.debt_review_export_unknown_counts, 1L, 1L))
        assertThat(file.readText()).doesNotContain("PRIVATE_UNKNOWN_ONLY")
        assertThat(file.readText()).doesNotContain("PRIVATE_ACCOUNT")
        assertThat(file.readText()).doesNotContain("987654321234")
        assertThat(db.debtDao().getAllDebts()).hasSize(2)
        assertThat(db.debtDao().getAllPayments()).hasSize(2)
    }

    private suspend fun actor(id: UUID) =
        authority.open(authority.beginBoundary(), LedgerAuthority.VerifiedActor(id, "synthetic-review"))

    private suspend fun rawDebt(scope: String, name: String, amount: Long): Long =
        db.debtDao().insertDebt(DebtEntity(
            personName = name, type = "LEND", originalAmountCents = amount,
            createdAt = 10L, note = "PRIVATE_NOTE", scopeKey = scope,
        ))

    private suspend fun seed() {
        val local = rawDebt("LOCAL", "PRIVATE_LOCAL", 0L)
        val unknown = rawDebt("QUARANTINE", "PRIVATE_UNKNOWN", 987654321234L)
        val account = rawDebt("ACCOUNT:$a", "PRIVATE_A", 987654321234L)
        val other = rawDebt("ACCOUNT:$b", "PRIVATE_B", 987654321234L)
        rawDebt("LOCAL", "NORMAL_PERSONAL", 987654321234L)
        for ((scope, debt) in listOf("LOCAL" to local, "QUARANTINE" to unknown, "ACCOUNT:$a" to account, "ACCOUNT:$b" to other)) {
            db.debtDao().insertPayment(DebtPaymentEntity(
                debtId = debt, amountCents = 987654321234L, paidAt = 20L,
                note = "PRIVATE_NOTE", scopeKey = scope,
            ))
        }
    }

    class WriteOnlyProvider : ContentProvider() {
        lateinit var target: File
        var writes = 0
        var deniedReads = 0
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
        override fun getType(uri: Uri) = "text/plain"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            if (!mode.contains('w')) {
                deniedReads++
                throw FileNotFoundException("read-back unavailable")
            }
            writes++
            return ParcelFileDescriptor.open(target,
                ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE or ParcelFileDescriptor.MODE_WRITE_ONLY)
        }
    }
}
