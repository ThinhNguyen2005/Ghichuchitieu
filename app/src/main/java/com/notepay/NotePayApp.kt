package com.notepay

import android.app.Application
import android.os.StrictMode
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.notepay.worker.NotificationWatchdog
import com.notepay.worker.ReminderScheduler
import com.notepay.worker.SharedWalletSyncWorker
import com.notepay.worker.SubscriptionReminderWorker
import com.notepay.core.platform.LocaleHelper
import com.notepay.core.common.AppLogger
import com.notepay.data.datastore.AiSettingsDataStore
import com.notepay.data.local.LedgerAuthority
import com.notepay.data.sync.SharedWalletRealtimeManager
import com.notepay.domain.repository.AuthRepository
import com.notepay.core.platform.widget.WidgetUpdateHelper
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.CancellationException
import javax.inject.Inject
import kotlin.time.Duration.Companion.milliseconds

@HiltAndroidApp
class NotePayApp : Application(), Configuration.Provider {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var aiSettingsDataStore: AiSettingsDataStore

    @Inject lateinit var ledgerAuthority: LedgerAuthority
    @Inject lateinit var authRepository: AuthRepository
    @Inject lateinit var sharedWalletRealtime: SharedWalletRealtimeManager

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    private val isRunningInRobolectric: Boolean by lazy {
        runCatching {
            Class.forName("org.robolectric.Robolectric")
            true
        }.getOrDefault(false)
    }

    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    override fun onCreate() {
        super.onCreate()
        LocaleHelper.initializeOnAppStart(this)
        if (!isRunningInRobolectric) {
            observeLedgerSession()
            migrateLegacyAiSettings()
            scheduleBackgroundWorkers()
        }
        if (BuildConfig.DEBUG){
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder()
                    .detectDiskWrites()
                    .detectDiskReads()
                    .detectNetwork()
                    .penaltyLog()
                    .build()
            )
        }
    }

    private fun observeLedgerSession() {
        // A single shared auth stream is observed for the whole process, including workers.
        applicationScope.launch { authRepository.observeAuthState().collect {} }
        applicationScope.launch(Dispatchers.IO) {
            ledgerAuthority.permit.collectLatest { permit ->
                // Supersede any prior widget snapshot when auth/storage availability changes.
                WidgetUpdateHelper.notifyWidgetsDataChanged(applicationContext)
                try {
                    if (permit?.accountScope != null) sharedWalletRealtime.startForJoinedWallets()
                    else sharedWalletRealtime.stopAll()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) { /* next verified sync can restore subscriptions */ }
            }
        }
    }

    private fun migrateLegacyAiSettings() {
        applicationScope.launch(Dispatchers.IO) {
            try {
                aiSettingsDataStore.migrateLegacyApiKeyIfNeeded()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // API-key migration is best-effort and must not block app startup.
            }
        }
    }

    private fun scheduleBackgroundWorkers() {
        applicationScope.launch {
            try {
                delay(2_000L.milliseconds)
                SubscriptionReminderWorker.schedule(applicationContext)
                ReminderScheduler.scheduleDailyReminder(applicationContext)
                NotificationWatchdog.schedule(applicationContext)
                SharedWalletSyncWorker.schedulePeriodic(applicationContext)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Throwable) {
                AppLogger.e(TAG, "Failed to schedule background workers", e)
            }
        }
    }

    private companion object {
        const val TAG = "NotePayApp"
    }
}

