package com.notepay.worker

import android.app.Application
import androidx.work.ListenableWorker.Result
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.google.common.truth.Truth.assertThat
import com.notepay.data.local.DatabaseReadiness
import com.notepay.domain.model.SyncSummary
import com.notepay.domain.repository.SharedWalletRepository
import com.notepay.domain.shared.SharedWalletPermissionDeniedException
import com.notepay.domain.shared.SharedWalletSessionRequiredException
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import kotlin.test.assertFailsWith

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SharedWalletSyncWorkerTest {

    private val repository = mockk<SharedWalletRepository> {
        every { isCloudConfigured } returns true
    }

    private val databaseReadiness = mockk<DatabaseReadiness> {
        coEvery { ensureReady() } returns true
    }

    @Test
    fun resultFailureIsNotSuccessAtOrAfterRetryLimit() = runTest {
        coEvery { repository.syncAllSharedWallets() } returns kotlin.Result.failure(IOException("offline"))
        assertRetryBoundary()
    }

    @Test
    fun thrownExceptionUsesSameBoundedRetryPolicy() = runTest {
        coEvery { repository.syncAllSharedWallets() } throws IOException("offline")
        assertRetryBoundary()
    }

    @Test
    fun partialPushFailureIsNotSuccessAtOrAfterRetryLimit() = runTest {
        coEvery { repository.syncAllSharedWallets() } returns kotlin.Result.success(
            SyncSummary(pushedCount = 2, failedPushCount = 1, pendingPushCount = 1, retryablePushCount = 1),
        )
        assertRetryBoundary()
    }

    @Test
    fun exhaustedOutboxRemainsUnsuccessfulEvenWithoutCurrentPushFailure() = runTest {
        coEvery { repository.syncAllSharedWallets() } returns kotlin.Result.success(
            SyncSummary(pulledWalletsCount = 1, pendingPushCount = 1),
        )
        assertThat(worker(0).doWork()).isEqualTo(failure("outbox_unresolved"))
    }

    @Test
    fun sessionAndPermissionErrorsStopImmediateRetriesWithoutReportingSuccess() = runTest {
        coEvery { repository.syncAllSharedWallets() } returns
            kotlin.Result.failure(SharedWalletSessionRequiredException())
        assertThat(worker(0).doWork()).isEqualTo(failure("sign_in_required"))

        coEvery { repository.syncAllSharedWallets() } throws SharedWalletPermissionDeniedException()
        assertThat(worker(0).doWork()).isEqualTo(failure("permission_denied"))
    }

    @Test
    fun cancellationIsRethrownWhetherThrownOrReturnedInResult() = runTest {
        val cancelled = CancellationException("cancelled")
        coEvery { repository.syncAllSharedWallets() } throws cancelled
        assertThat(assertFailsWith<CancellationException> { worker(0).doWork() }).isSameInstanceAs(cancelled)

        coEvery { repository.syncAllSharedWallets() } returns kotlin.Result.failure(cancelled)
        assertThat(assertFailsWith<CancellationException> { worker(0).doWork() }).isSameInstanceAs(cancelled)
    }

    @Test
    fun reconnectCanSucceedAndAnEmptyOutboxDoesNotRetry() = runTest {
        coEvery { repository.syncAllSharedWallets() } returnsMany listOf(
            kotlin.Result.failure(IOException("offline")),
            kotlin.Result.success(SyncSummary(pushedCount = 1)),
            kotlin.Result.success(SyncSummary()),
        )
        assertThat(worker(0).doWork()).isEqualTo(Result.retry())
        assertThat(worker(1).doWork()).isEqualTo(Result.success())
        assertThat(worker(0).doWork()).isEqualTo(Result.success())
        coVerify(exactly = 3) { repository.syncAllSharedWallets() }
    }

    @Test
    fun offlineOnlyConfigurationDoesNotCallRepositorySync() = runTest {
        every { repository.isCloudConfigured } returns false
        assertThat(worker(0).doWork()).isEqualTo(Result.success())
        coVerify(exactly = 0) { repository.syncAllSharedWallets() }
        coVerify(exactly = 0) { databaseReadiness.ensureReady() }
    }

    @Test
    fun blockedStorageCannotStartSyncAndRecoveryAllowsLaterWork() = runTest {
        coEvery { databaseReadiness.ensureReady() } returns false
        for (attempt in listOf(0, 3)) {
            assertThat(worker(attempt).doWork()).isEqualTo(
                Result.failure(workDataOf("reason" to "storage_unavailable")),
            )
        }
        coVerify(exactly = 0) { repository.syncAllSharedWallets() }

        coEvery { databaseReadiness.ensureReady() } returns true
        coEvery { repository.syncAllSharedWallets() } returns kotlin.Result.success(SyncSummary())
        assertThat(worker(0).doWork()).isEqualTo(Result.success())
        coVerify(exactly = 1) { repository.syncAllSharedWallets() }
        coVerify(exactly = 3) { databaseReadiness.ensureReady() }
    }

    private suspend fun assertRetryBoundary() {
        for (attempt in 0..2) assertThat(worker(attempt).doWork()).isEqualTo(Result.retry())
        for (attempt in 3..4) assertThat(worker(attempt).doWork()).isEqualTo(failure("retries_exhausted"))
    }

    private fun failure(reason: String): Result = Result.failure(workDataOf("sync_failure" to reason))

    private fun worker(attempt: Int): SharedWalletSyncWorker {
        val params = mockk<WorkerParameters>(relaxed = true)
        every { params.runAttemptCount } returns attempt
        return SharedWalletSyncWorker(RuntimeEnvironment.getApplication(), params, repository, databaseReadiness)
    }
}
