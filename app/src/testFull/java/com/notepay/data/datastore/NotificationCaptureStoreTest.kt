package com.notepay.data.datastore

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.google.common.truth.Truth.assertThat
import com.notepay.domain.model.TransactionType
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class NotificationCaptureStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val activeJobs = mutableListOf<CompletableJob>()

    @After
    fun tearDown() = runBlocking {
        activeJobs.forEach { it.cancelAndJoin() }
        activeJobs.clear()
    }

    @Test
    fun `tryReserveDedupeKey persists across new store instances on same file`() = runTest {
        val file = newStoreFile("durable_dedupe")
        var now = 1_700_000_000_000L

        val (job1, dataStore1) = openDataStore(file)
        val firstStore = NotificationCaptureStore(dataStore1) { now }
        assertThat(firstStore.tryReserveDedupeKey("com.tpbank|tx-123")).isTrue()
        assertThat(firstStore.tryReserveDedupeKey("com.tpbank|tx-123")).isFalse()
        job1.cancelAndJoin()

        now += 60_000L
        val (_, dataStore2) = openDataStore(file)
        val restartedStore = NotificationCaptureStore(dataStore2) { now }
        assertThat(restartedStore.tryReserveDedupeKey("com.tpbank|tx-123")).isFalse()
        assertThat(restartedStore.tryReserveDedupeKey("com.tpbank|tx-456")).isTrue()
    }

    @Test
    fun `tryReserveDedupeKey expires entries after 24 hours`() = runTest {
        var now = 1_700_000_000_000L
        val (_, dataStore) = openDataStore(newStoreFile("dedupe_ttl"))
        val store = NotificationCaptureStore(dataStore) { now }

        assertThat(store.tryReserveDedupeKey("bank-key-1")).isTrue()

        now += 24L * 60 * 60 * 1_000 - 1
        assertThat(store.tryReserveDedupeKey("bank-key-1")).isFalse()

        now += 1L
        assertThat(store.tryReserveDedupeKey("bank-key-1")).isTrue()
    }

    @Test
    fun `tryReserveDedupeKey caps persisted entries at 200 keeping newest`() = runTest {
        var now = 1_700_000_000_000L
        val (_, dataStore) = openDataStore(newStoreFile("dedupe_cap"))
        val store = NotificationCaptureStore(dataStore) { now }

        repeat(220) { index ->
            now += 1_000L
            assertThat(store.tryReserveDedupeKey("key-$index")).isTrue()
        }

        val rawSet = dataStore.data.first()[NotificationCaptureStore.DEDUPE_KEY].orEmpty()
        assertThat(rawSet).hasSize(200)
        // Oldest keys (0..19) were evicted while newest keys (20..219) remain reserved.
        assertThat(store.tryReserveDedupeKey("key-219")).isFalse()
        assertThat(store.tryReserveDedupeKey("key-20")).isFalse()
        assertThat(store.tryReserveDedupeKey("key-19")).isTrue()
        assertThat(store.tryReserveDedupeKey("key-0")).isTrue()
    }

    @Test
    fun `savePending and read enforce 7-day TTL and 100-entry cap`() = runTest {
        var now = 1_700_000_000_000L
        val (_, dataStore) = openDataStore(newStoreFile("pending_ttl_cap"))
        val store = NotificationCaptureStore(dataStore) { now }

        val expiring = pendingItem(id = "old-1", dedupeKey = "dedupe-old-1", createdAt = now)
        assertThat(store.savePending(expiring)).isTrue()

        now += 7L * 24 * 60 * 60 * 1_000 - 1
        assertThat(store.processPendingDecision("old-1") { null }?.pending).isEqualTo(expiring)
        now += 1L
        assertThat(store.processPendingDecision("old-1") { error("Expired pending capture processed") }).isNull()
        assertThat(dataStore.data.first()[NotificationCaptureStore.PENDING_KEY].orEmpty()).isEmpty()

        repeat(115) { index ->
            now += 1_000L
            assertThat(
                store.savePending(
                    pendingItem(id = "p-$index", dedupeKey = "dedupe-$index", createdAt = now),
                ),
            ).isTrue()
        }

        val rawPending = dataStore.data.first()[NotificationCaptureStore.PENDING_KEY].orEmpty()
        assertThat(rawPending).hasSize(100)
        assertThat(store.processPendingDecision("p-0") { error("Evicted capture processed") }).isNull()
        assertThat(store.processPendingDecision("p-14") { error("Evicted capture processed") }).isNull()
        assertThat(store.processPendingDecision("p-15") { null }?.pending?.id).isEqualTo("p-15")
        assertThat(store.processPendingDecision("p-114") { true }?.approved).isTrue()
    }

    @Test
    fun `processPendingDecision caps learning entries at 100 keeping most recently updated`() = runTest {
        var now = 1_700_000_000_000L
        val (_, dataStore) = openDataStore(newStoreFile("learning_cap"))
        val store = NotificationCaptureStore(dataStore) { now }

        repeat(110) { index ->
            now += 1_000L
            val item = pendingItem(
                id = "learn-$index",
                fingerprint = "fp-$index",
                dedupeKey = "learn-dedupe-$index",
                createdAt = now,
            )
            assertThat(store.savePending(item)).isTrue()
            assertThat(store.processPendingDecision(item.id) { false }?.approved).isFalse()
        }

        val rawLearning = dataStore.data.first()[NotificationCaptureStore.LEARNING_KEY].orEmpty()
        assertThat(rawLearning).hasSize(100)
        assertThat(store.learnedDecision("fp-0")).isEqualTo(LearnedCaptureDecision.NONE)
        assertThat(store.learnedDecision("fp-9")).isEqualTo(LearnedCaptureDecision.NONE)
        assertThat(store.learnedDecision("fp-10")).isEqualTo(LearnedCaptureDecision.REJECTED)
        assertThat(store.learnedDecision("fp-109")).isEqualTo(LearnedCaptureDecision.REJECTED)
    }

    @Test
    fun `concurrent tryReserveDedupeKey calls reserve the same key exactly once`() = runTest {
        val now = 1_700_000_000_000L
        val (_, dataStore) = openDataStore(newStoreFile("concurrent_dedupe"))
        val store = NotificationCaptureStore(dataStore) { now }

        val results = (1..20).map {
            async(Dispatchers.Default) {
                store.tryReserveDedupeKey("shared-bank-notification")
            }
        }.awaitAll()

        assertThat(results.count { it }).isEqualTo(1)
        assertThat(results.count { !it }).isEqualTo(19)
    }

    private fun newStoreFile(prefix: String): File =
        File(tempFolder.root, "${prefix}_${System.nanoTime()}.preferences_pb")

    private fun openDataStore(file: File): Pair<CompletableJob, DataStore<Preferences>> {
        val job = SupervisorJob()
        activeJobs += job
        val dataStore = PreferenceDataStoreFactory.create(
            scope = CoroutineScope(job + Dispatchers.IO),
            produceFile = { file },
        )
        return job to dataStore
    }

    private fun pendingItem(
        id: String,
        dedupeKey: String,
        createdAt: Long,
        fingerprint: String = "fp-default",
    ) = PendingBankNotification(
        id = id,
        fingerprint = fingerprint,
        dedupeKey = dedupeKey,
        amountCents = 50_000_00L,
        type = TransactionType.EXPENSE,
        note = "Coffee",
        walletId = 1L,
        primaryPackageName = "com.tpbank",
        createdAtMillis = createdAt,
    )
}
