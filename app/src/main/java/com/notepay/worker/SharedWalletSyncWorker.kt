package com.notepay.worker

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.notepay.core.common.AppLogger
import com.notepay.core.common.DiagnosticEvent
import com.notepay.data.local.DatabaseReadiness
import com.notepay.domain.repository.SharedWalletRepository
import com.notepay.domain.shared.SharedWalletPermissionDeniedException
import com.notepay.domain.shared.SharedWalletSessionRequiredException
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

/**
 * Background WorkManager worker flushing pending outbox entries to Supabase
 * when network connectivity returns and pulling remote changes.
 */
@HiltWorker
class SharedWalletSyncWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted workerParams: WorkerParameters,
    private val sharedWalletRepository: SharedWalletRepository,
    private val databaseReadiness: DatabaseReadiness,
) : CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result {
        if (!sharedWalletRepository.isCloudConfigured) {
            return Result.success()
        }
        if (!databaseReadiness.ensureReady()) return Result.failure(workDataOf("reason" to "storage_unavailable"))
        val outcome = try {
            sharedWalletRepository.syncAllSharedWallets()
        } catch (error: Exception) {
            return resultForError(error)
        }
        return outcome.fold(
            onSuccess = { summary ->
                when {
                    !summary.hasOutstandingPushes -> Result.success()
                    summary.retryablePushCount > 0 -> retryOrFail()
                    else -> stopCycle("outbox_unresolved")
                }
            },
            onFailure = ::resultForError,
        )
    }

    private fun resultForError(error: Throwable): Result = when (error) {
        is CancellationException, is Error -> throw error
        is SharedWalletSessionRequiredException -> stopCycle("sign_in_required")
        is SharedWalletPermissionDeniedException -> stopCycle("permission_denied")
        else -> retryOrFail()
    }

    // runAttemptCount starts at 0. Three retries means four executions at most.
    private fun retryOrFail(): Result =
        if (runAttemptCount < MAX_WORK_RETRIES) Result.retry() else stopCycle("retries_exhausted")

    // WorkManager ends one-time work with FAILED, but schedules periodic work at
    // its regular next interval; neither resumes this cycle's immediate retries.
    private fun stopCycle(reason: String): Result = Result.failure(workDataOf("sync_failure" to reason))

    companion object {
        private const val ONE_TIME_WORK_NAME = "shared_wallet_sync_one_time"
        private const val PERIODIC_WORK_NAME = "shared_wallet_sync_periodic"
        private const val MAX_WORK_RETRIES = 3

        fun enqueueOneTime(context: Context) {
            try {
                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
                val request = OneTimeWorkRequestBuilder<SharedWalletSyncWorker>()
                    .setConstraints(constraints)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30L, TimeUnit.SECONDS)
                    .build()
                WorkManager.getInstance(context).enqueueUniqueWork(
                    ONE_TIME_WORK_NAME,
                    ExistingWorkPolicy.APPEND_OR_REPLACE,
                    request,
                )
            } catch (_: Exception) {
                AppLogger.record(DiagnosticEvent.SYNC_ONE_TIME_SCHEDULE_SKIPPED)
            }
        }

        fun schedulePeriodic(context: Context) {
            try {
                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
                val request = PeriodicWorkRequestBuilder<SharedWalletSyncWorker>(
                    15L,
                    TimeUnit.MINUTES,
                )
                    .setConstraints(constraints)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1L, TimeUnit.MINUTES)
                    .build()
                WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                    PERIODIC_WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request,
                )
            } catch (_: Exception) {
                AppLogger.record(DiagnosticEvent.SYNC_PERIODIC_SCHEDULE_SKIPPED)
            }
        }
    }
}
