package com.notepay.feature.assets.export

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.room.withTransaction
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import com.notepay.MainDispatcherRule
import com.notepay.data.local.LedgerAuthority
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.ScopedReportLedger
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import com.notepay.data.mapper.TransactionMapper
import com.notepay.data.mapper.WalletMapper
import com.notepay.domain.export.ExportFormat
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.util.UUID
import kotlin.test.assertFails
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Real Room + actual file ContentResolver, synthetic principals; no provider/chooser hardware claim. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
@OptIn(ExperimentalCoroutinesApi::class)
class ScopedReportExportTest {
    @get:Rule val mainDispatcherRule = MainDispatcherRule()
    private lateinit var database: NotePayDatabase
    private lateinit var authority: LedgerAuthority
    private lateinit var ledger: ScopedReportLedger
    private lateinit var root: File
    private lateinit var context: Context
    private val a = UUID.fromString("11111111-1111-4111-8111-111111111111")
    private val b = UUID.fromString("22222222-2222-4222-8222-222222222222")

    @Before fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        root = File(app.cacheDir, "report-test-${UUID.randomUUID()}").apply { mkdirs() }
        context = mockk {
            every { contentResolver } returns app.contentResolver
            every { cacheDir } returns root
            every { getString(any<Int>()) } returns "TYPE"
        }
        database = Room.inMemoryDatabaseBuilder(app, NotePayDatabase::class.java)
            .addCallback(NotePayDatabase.LEDGER_CONTROL_CREATE_CALLBACK).allowMainThreadQueries().build()
        authority = LedgerAuthority(database, Dispatchers.IO)
        ledger = ScopedReportLedger(database, authority, TransactionMapper(), WalletMapper())
    }

    @After fun tearDown() {
        database.close()
        root.deleteRecursively()
    }

    private suspend fun actor(id: UUID): LedgerAuthority.Permit =
        authority.open(authority.beginBoundary(), LedgerAuthority.VerifiedActor(id, "synthetic-not-a-real-token"))

    private suspend fun seed(lease: LedgerAuthority.Permit, scope: String, label: String) {
        authority.transact(lease) {
            val shared = scope.startsWith("ACCOUNT:")
            val dao = database.scopedLedgerDao()
            val walletId = dao.insertWallet(WalletEntity(
                name = "wallet_$label", initialBalanceCents = 0L, iconKey = "cash", colorKey = "primary",
                createdAt = 1_000L, isShared = shared, remoteId = if (shared) UUID.randomUUID().toString() else null,
                sharedRole = if (shared) "OWNER" else null, scopeKey = scope,
                syncStatus = if (shared) "SYNCED" else "LOCAL_ONLY",
            ))
            dao.insertTransaction(TransactionEntity(
                amountCents = 100L, type = "EXPENSE", category = "FOOD", note = "note_$label",
                occurredAt = 1_000L, walletId = walletId, createdAt = 1_000L, scopeKey = scope,
                syncStatus = if (shared) "SYNCED" else "LOCAL_ONLY",
            ))
        }
    }

    @Test fun realRoomSnapshotNeverMixesWalletsAndRowsAcrossActors() = runTest {
        val permitA = actor(a)
        seed(permitA, "LOCAL", "local")
        seed(permitA, checkNotNull(permitA.accountScope), "actor_a")
        seed(permitA, "QUARANTINE", "unknown")
        val first = ledger.read(permitA)
        assertThat(first.transactions.map { it.note }).containsExactly("note_local", "note_actor_a")
        assertThat(first.wallets.map { it.name }).containsExactly("wallet_local", "wallet_actor_a")

        val permitB = actor(b)
        seed(permitB, checkNotNull(permitB.accountScope), "actor_b")
        val second = ledger.read(permitB)
        assertThat(second.transactions.map { it.note }).containsExactly("note_local", "note_actor_b")
        assertThat(second.wallets.map { it.name }).containsExactly("wallet_local", "wallet_actor_b")
        assertFails { ledger.read(permitA) }
    }

    @Test fun staleSafCallbackCannotWriteNewActorReportAndFreshPickerWritesOnlyItsScope() = runTest {
        val permitA = actor(a)
        seed(permitA, "LOCAL", "local")
        seed(permitA, checkNotNull(permitA.accountScope), "actor_a")
        val oldVm = ExportReportViewModel(ledger, Dispatchers.IO, context)
        val untouched = File(root, "untouched.csv").apply { writeText("sentinel") }
        oldVm.state.test {
            var state = awaitItem()
            while (!state.isReady) state = awaitItem()
            oldVm.selectFormat(ExportFormat.CSV)
            while (awaitItem().format != ExportFormat.CSV) { /* wait for frozen request preview */ }
            assertThat(oldVm.beginSave()).endsWith(".csv")
            val permitB = actor(b)
            seed(permitB, checkNotNull(permitB.accountScope), "actor_b")
            assertThat(oldVm.writeToUri(Uri.fromFile(untouched))).isNull()
            assertThat(untouched.readText()).isEqualTo("sentinel")
            assertThat(oldVm.createShareUri()).isNull()
            cancelAndIgnoreRemainingEvents()
        }

        val freshVm = ExportReportViewModel(ledger, Dispatchers.IO, context)
        val fresh = File(root, "fresh.csv").apply { createNewFile() }
        freshVm.state.test {
            var state = awaitItem()
            while (!state.isReady) state = awaitItem()
            assertThat(freshVm.writeToUri(Uri.fromFile(untouched))).isNull()
            freshVm.selectFormat(ExportFormat.CSV)
            while (awaitItem().format != ExportFormat.CSV) { /* wait for frozen request preview */ }
            assertThat(freshVm.beginSave()).endsWith(".csv")
            val result = checkNotNull(freshVm.writeToUri(Uri.fromFile(fresh)))
            assertThat(result.mimeType).isEqualTo("text/csv")
            val contents = fresh.readText()
            assertThat(contents).contains("note_actor_b")
            assertThat(contents).contains("wallet_actor_b")
            assertThat(contents).contains("note_local")
            assertThat(contents).doesNotContain("actor_a")
            assertThat(freshVm.writeToUri(Uri.fromFile(untouched))).isNull()
            assertThat(untouched.readText()).isEqualTo("sentinel")
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test fun oldShareActionCannotGrantAfterDurableEpochChangeAndCachePathsAreUnique() = runTest {
        val prior = authority.open(authority.beginBoundary())
        seed(prior, "LOCAL", "local")
        val vm = ExportReportViewModel(ledger, Dispatchers.IO, context)
        val first = createReportCacheFile(root, "notepay_baocao_20261231.csv").apply { writeText("first") }
        val second = createReportCacheFile(root, "notepay_baocao_20261231.csv").apply { writeText("second") }
        assertThat(first.absolutePath).isNotEqualTo(second.absolutePath)
        assertThat(first.readText()).isEqualTo("first")
        val oldTicket = ReportShare(Uri.fromFile(first), "text/csv", prior)
        authority.withRestoreExclusive {
            database.withTransaction {
                val dao = database.ledgerControlDao()
                assertThat(dao.markLedgerCommitted(prior.epoch, "new-epoch", "restore-test", "fixture")).isEqualTo(1)
                assertThat(dao.markSettingsApplied("new-epoch", "restore-test")).isEqualTo(1)
                assertThat(dao.complete("new-epoch", "restore-test")).isEqualTo(1)
            }
        }
        val durable = checkNotNull(database.ledgerControlDao().read())
        assertThat(durable.epoch).isEqualTo("new-epoch")
        assertThat(durable.phase).isEqualTo("IDLE")
        val reopened = checkNotNull(ledger.currentPermit()) { "committed replacement did not reopen LOCAL admission" }
        assertThat(reopened.epoch).isEqualTo("new-epoch")
        assertThat(reopened).isNotSameInstanceAs(prior)
        assertThat(reopened.accountScope).isNull()
        val currentReport = ledger.read(reopened)
        assertThat(currentReport.transactions.map { it.note }).containsExactly("note_local")
        assertThat(currentReport.wallets.map { it.name }).containsExactly("wallet_local")
        val outcome = CompletableDeferred<Boolean>()
        vm.launchShare(oldTicket, launch = { _, _ -> outcome.complete(true) }, onFailure = { outcome.complete(false) })
        assertThat(outcome.await()).isFalse()
        assertFails { ledger.publish(prior) { error("publication must not execute") } }
        assertThat(first.readText()).isEqualTo("first")
    }
}
