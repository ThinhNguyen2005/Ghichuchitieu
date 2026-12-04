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
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import javax.inject.Inject
import kotlin.time.Duration.Companion.milliseconds

@HiltAndroidApp
class NotePayApp : Application(), Configuration.Provider {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var aiSettingsDataStore: AiSettingsDataStore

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
            applicationScope.launch(Dispatchers.IO) {
                try {
                    aiSettingsDataStore.migrateLegacyApiKeyIfNeeded()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // API-key migration is best-effort and must not block app startup.
                }
            }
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

    private companion object {
        const val TAG = "NotePayApp"
    }
}

