package com.notepay.data.backup

import android.content.Context
import com.notepay.core.platform.LocaleHelper
import com.notepay.data.datastore.AppSettingsDataStore
import com.notepay.worker.ReminderScheduler
import dagger.hilt.android.qualifiers.ApplicationContext
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

/** Bind only after ownership/restore actor integration; no no-op fallback. */
@Singleton
class AndroidRestorePlatformReconciler @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val appSettingsDataStore: AppSettingsDataStore,
) : RestorePlatformReconciler {
    override suspend fun reconcile(preferences: JSONObject?) {
        if (preferences == null) return
        if (preferences.has("appLanguage")) {
            LocaleHelper.applyLocaleForRestore(context, preferences.getString("appLanguage"))
        }
        val dailyTouched = preferences.has("dailyReminderEnabled") ||
            preferences.has("reminderHour") || preferences.has("reminderMinute")
        val weeklyTouched = preferences.has("weeklyDigestEnabled")
        if (dailyTouched || weeklyTouched) {
            val current = appSettingsDataStore.readBackupSnapshot()
            ReminderScheduler.reconcileForRestore(
                context = context,
                dailyEnabled = current.dailyReminderEnabled.takeIf { dailyTouched },
                hour = current.reminderHour,
                minute = current.reminderMinute,
                weeklyEnabled = current.weeklyDigestEnabled.takeIf { weeklyTouched },
            )
        }
    }
}
