package com.notepay.data.local

import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.notepay.data.local.dao.SyncOutboxDao
import com.notepay.data.local.entity.SyncOutboxEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class SyncOutboxDaoTest {

    private lateinit var db: NotePayDatabase
    private lateinit var outboxDao: SyncOutboxDao

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            NotePayDatabase::class.java,
        )
            .allowMainThreadQueries()
            .build()
        outboxDao = db.syncOutboxDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun getRetryable_returnsPendingAndFailedBelowMaxRetriesInFifoOrder() = runTest {
        outboxDao.upsert(
            sampleOutbox(
                operationId = "op-3",
                status = SyncOutboxEntity.STATUS_PENDING,
                retryCount = 0,
                createdAt = 3_000L,
            ),
        )
        outboxDao.upsert(
            sampleOutbox(
                operationId = "op-1",
                status = SyncOutboxEntity.STATUS_FAILED,
                retryCount = 2,
                createdAt = 1_000L,
            ),
        )
        outboxDao.upsert(
            sampleOutbox(
                operationId = "op-2",
                status = SyncOutboxEntity.STATUS_PENDING,
                retryCount = 0,
                createdAt = 2_000L,
            ),
        )
        outboxDao.upsert(
            sampleOutbox(
                operationId = "op-exhausted",
                status = SyncOutboxEntity.STATUS_FAILED,
                retryCount = 3,
                createdAt = 500L,
            ),
        )
        outboxDao.upsert(
            sampleOutbox(
                operationId = "op-synced",
                status = SyncOutboxEntity.STATUS_SYNCED,
                retryCount = 0,
                createdAt = 100L,
            ),
        )

        val retryable = outboxDao.getRetryable(maxRetries = 3)
        assertThat(retryable.map { it.operationId })
            .containsExactly("op-1", "op-2", "op-3")
            .inOrder()

        val all = outboxDao.getAll()
        assertThat(all.map { it.operationId })
            .containsExactly("op-synced", "op-exhausted", "op-1", "op-2", "op-3")
            .inOrder()
        assertThat(outboxDao.observePendingCount().first()).isEqualTo(4)
    }

    @Test
    fun backlogIncludesBlockedAndExhaustedButDoesNotRetryThem() = runTest {
        val pending = sampleOutbox(operationId = "pending", status = SyncOutboxEntity.STATUS_PENDING)
        val transient = sampleOutbox(operationId = "transient", status = SyncOutboxEntity.STATUS_FAILED, retryCount = 1)
        val exhausted = transient.copy(operationId = "exhausted", retryCount = 3)
        val denied = transient.copy(operationId = "denied", lastError = SyncOutboxEntity.ERROR_PERMISSION_DENIED)
        val unknown = pending.copy(operationId = "unknown", entityType = "UNSUPPORTED")
        val synced = pending.copy(operationId = "synced", status = SyncOutboxEntity.STATUS_SYNCED)
        listOf(pending, transient, exhausted, denied, unknown, synced).forEach { outboxDao.upsert(it) }

        assertThat(outboxDao.getBacklog(maxRetries = 3).pendingCount).isEqualTo(5)
        assertThat(outboxDao.getBacklog(maxRetries = 3).retryableCount).isEqualTo(2)
        assertThat(outboxDao.getRetryable(maxRetries = 3).map { it.operationId })
            .containsExactly("pending", "transient", "unknown")
        assertThat(outboxDao.observePendingCount().first()).isEqualTo(5)
    }

    @Test
    fun updateStatus_enforcesOptimisticGuardsOnUpdatedAtPayloadAndStatus() = runTest {
        val payload = """{"amount":50000}"""
        outboxDao.upsert(
            sampleOutbox(
                operationId = "op-guard",
                status = SyncOutboxEntity.STATUS_PENDING,
                payloadJson = payload,
                retryCount = 0,
                createdAt = 1_000L,
                updatedAt = 1_000L,
            ),
        )

        val wrongTimestamp = outboxDao.updateStatus(
            operationId = "op-guard",
            expectedUpdatedAt = 999L,
            expectedPayloadJson = payload,
            expectedStatus = SyncOutboxEntity.STATUS_PENDING,
            status = SyncOutboxEntity.STATUS_FAILED,
            retryCount = 1,
            lastError = "timeout",
            updatedAt = 2_000L,
        )
        assertThat(wrongTimestamp).isEqualTo(0)

        val wrongPayload = outboxDao.updateStatus(
            operationId = "op-guard",
            expectedUpdatedAt = 1_000L,
            expectedPayloadJson = """{"amount":99999}""",
            expectedStatus = SyncOutboxEntity.STATUS_PENDING,
            status = SyncOutboxEntity.STATUS_FAILED,
            retryCount = 1,
            lastError = "timeout",
            updatedAt = 2_000L,
        )
        assertThat(wrongPayload).isEqualTo(0)

        val wrongStatus = outboxDao.updateStatus(
            operationId = "op-guard",
            expectedUpdatedAt = 1_000L,
            expectedPayloadJson = payload,
            expectedStatus = SyncOutboxEntity.STATUS_FAILED,
            status = SyncOutboxEntity.STATUS_SYNCED,
            retryCount = 0,
            lastError = null,
            updatedAt = 2_000L,
        )
        assertThat(wrongStatus).isEqualTo(0)

        val updated = outboxDao.updateStatus(
            operationId = "op-guard",
            expectedUpdatedAt = 1_000L,
            expectedPayloadJson = payload,
            expectedStatus = SyncOutboxEntity.STATUS_PENDING,
            status = SyncOutboxEntity.STATUS_FAILED,
            retryCount = 1,
            lastError = "offline",
            updatedAt = 2_000L,
        )
        assertThat(updated).isEqualTo(1)

        val stored = outboxDao.getByOperationId("op-guard")
        assertThat(stored?.status).isEqualTo(SyncOutboxEntity.STATUS_FAILED)
        assertThat(stored?.retryCount).isEqualTo(1)
        assertThat(stored?.lastError).isEqualTo("offline")
        assertThat(stored?.updatedAtEpochMs).isEqualTo(2_000L)

        // Stale caller repeating with previous expectedUpdatedAt is rejected.
        val staleRetry = outboxDao.updateStatus(
            operationId = "op-guard",
            expectedUpdatedAt = 1_000L,
            expectedPayloadJson = payload,
            expectedStatus = SyncOutboxEntity.STATUS_PENDING,
            status = SyncOutboxEntity.STATUS_SYNCED,
            retryCount = 0,
            lastError = null,
            updatedAt = 3_000L,
        )
        assertThat(staleRetry).isEqualTo(0)
    }

    @Test
    fun purgeSynced_removesOnlySyncedEntries() = runTest {
        outboxDao.upsert(sampleOutbox(operationId = "op-synced-1", status = SyncOutboxEntity.STATUS_SYNCED, createdAt = 1_000L))
        outboxDao.upsert(sampleOutbox(operationId = "op-pending-1", status = SyncOutboxEntity.STATUS_PENDING, createdAt = 2_000L))
        outboxDao.upsert(sampleOutbox(operationId = "op-failed-1", status = SyncOutboxEntity.STATUS_FAILED, createdAt = 3_000L))

        outboxDao.purgeSynced()

        assertThat(outboxDao.getAll().map { it.operationId })
            .containsExactly("op-pending-1", "op-failed-1")
            .inOrder()
    }

    @Test
    fun deleteAll_clearsOutboxAndResetsPendingCount() = runTest {
        outboxDao.upsert(sampleOutbox(operationId = "op-a", status = SyncOutboxEntity.STATUS_PENDING, createdAt = 1_000L))
        outboxDao.upsert(sampleOutbox(operationId = "op-b", status = SyncOutboxEntity.STATUS_FAILED, createdAt = 2_000L))

        outboxDao.deleteAll()

        assertThat(outboxDao.getAll()).isEmpty()
        assertThat(outboxDao.observePendingCount().first()).isEqualTo(0)
    }

    private fun sampleOutbox(
        operationId: String,
        status: String = SyncOutboxEntity.STATUS_PENDING,
        payloadJson: String = "{}",
        retryCount: Int = 0,
        createdAt: Long = 1_000L,
        updatedAt: Long = createdAt,
    ) = SyncOutboxEntity(
        operationId = operationId,
        entityType = SyncOutboxEntity.ENTITY_TYPE_TRANSACTION,
        entityId = "42",
        walletRemoteId = "wallet-remote-1",
        action = SyncOutboxEntity.ACTION_UPSERT,
        payloadJson = payloadJson,
        status = status,
        retryCount = retryCount,
        createdAtEpochMs = createdAt,
        updatedAtEpochMs = updatedAt,
    )
}
