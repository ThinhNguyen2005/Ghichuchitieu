package com.notepay.data.backup

import android.content.Context
import com.notepay.core.platform.LocaleHelper
import com.notepay.data.datastore.AdvisorFeedbackStore
import com.notepay.data.datastore.AiSettingsDataStore
import com.notepay.data.datastore.AppSettingsBackupPatch
import com.notepay.data.datastore.AppSettingsBackupSnapshot
import com.notepay.data.datastore.AppSettingsDataStore
import com.notepay.data.datastore.BudgetSettings
import com.notepay.data.datastore.BudgetSettingsStore
import com.notepay.data.datastore.CategoryLearningBackup
import com.notepay.data.datastore.CategoryLearningStoreImpl
import com.notepay.worker.ReminderScheduler
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Exports and imports all non-secret application preferences, category-learning habits,
 * advisor feedback, and flavor-specific auto-capture settings.
 */
@Singleton
class BackupPreferencesStore @Inject constructor(
    private val appSettingsDataStore: AppSettingsDataStore,
    private val budgetSettingsStore: BudgetSettingsStore,
    private val aiSettingsDataStore: AiSettingsDataStore,
    private val advisorFeedbackStore: AdvisorFeedbackStore,
    private val categoryLearningStore: CategoryLearningStoreImpl,
    private val autoCaptureBackupBridge: AutoCaptureBackupBridge,
    @param:ApplicationContext private val context: Context,
) {
    suspend fun exportPreferences(): BackupPreferences {
        val appSnapshot = readAppSnapshotOrDefault()
        val budgetSettings = safeRead(BudgetSettings()) { budgetSettingsStore.settings.first() }
        val cloudAiEnabled = safeRead(true) { aiSettingsDataStore.cloudAiEnabled.first() }
        val cloudModelName = safeRead(AiSettingsDataStore.DEFAULT_MODEL) {
            aiSettingsDataStore.cloudModelName.first()
        }
        val smartReceiptAiEnabled = safeRead(false) { aiSettingsDataStore.smartReceiptAiEnabled.first() }
        val advisorFeedbacks = safeRead(emptyMap()) { advisorFeedbackStore.feedbacks.first() }
        val categoryLearning = categoryLearningStore.exportAll()
        val autoCapture = safeRead(null) { autoCaptureBackupBridge.read() }

        return BackupPreferences(
            themeColor = appSnapshot.themeColor,
            themeCustomColor = "#1B7F4F",
            themeMode = appSnapshot.themeMode,
            currencyCode = appSnapshot.currencyCode,
            currencySymbolPosition = appSnapshot.currencySymbolPosition,
            currencyThousandSeparator = appSnapshot.currencyThousandSeparator,
            appLanguage = appSnapshot.appLanguage,
            liquidGlassEnabled = appSnapshot.liquidGlassEnabled,
            hapticFeedbackEnabled = appSnapshot.hapticFeedbackEnabled,
            dailyReminderEnabled = appSnapshot.dailyReminderEnabled,
            reminderHour = appSnapshot.reminderHour,
            reminderMinute = appSnapshot.reminderMinute,
            budgetAlertsEnabled = appSnapshot.budgetAlertsEnabled,
            weeklyDigestEnabled = appSnapshot.weeklyDigestEnabled,
            homeBackgroundPreset = appSnapshot.homeBackgroundPreset,
            homeBackgroundBlurEnabled = appSnapshot.homeBackgroundBlurEnabled,
            homeSmartTipsDismissed = appSnapshot.homeSmartTipsDismissed,
            homeBalanceHidden = appSnapshot.homeBalanceHidden,
            monthlyBudgetCents = budgetSettings.monthlyBudgetCents,
            cloudAiEnabled = cloudAiEnabled,
            cloudModelName = cloudModelName,
            smartReceiptAiEnabled = smartReceiptAiEnabled,
            autoCaptureEnabled = autoCapture?.autoCaptureEnabled,
            enabledPackages = autoCapture?.enabledPackages,
            categoryHabits = categoryLearning.intEntries,
            categoryHabitStrings = categoryLearning.stringEntries,
            categoryHabitStringSets = categoryLearning.stringSetEntries,
            advisorFeedbacks = advisorFeedbacks,
        )
    }

    fun serializePreferences(preferences: BackupPreferences): JSONObject = JSONObject().apply {
        put("themeColor", preferences.themeColor)
        put("themeCustomColor", preferences.themeCustomColor)
        put("themeMode", preferences.themeMode)
        put("currencyCode", preferences.currencyCode)
        put("currencySymbolPosition", preferences.currencySymbolPosition)
        put("currencyThousandSeparator", preferences.currencyThousandSeparator)
        put("appLanguage", preferences.appLanguage)
        preferences.liquidGlassEnabled?.let { put("liquidGlassEnabled", it) }
        put("hapticFeedbackEnabled", preferences.hapticFeedbackEnabled)
        put("dailyReminderEnabled", preferences.dailyReminderEnabled)
        put("reminderHour", preferences.reminderHour)
        put("reminderMinute", preferences.reminderMinute)
        put("budgetAlertsEnabled", preferences.budgetAlertsEnabled)
        put("weeklyDigestEnabled", preferences.weeklyDigestEnabled)
        put("homeBackgroundPreset", preferences.homeBackgroundPreset)
        put("homeBackgroundBlurEnabled", preferences.homeBackgroundBlurEnabled)
        put("homeSmartTipsDismissed", preferences.homeSmartTipsDismissed)
        put("homeBalanceHidden", preferences.homeBalanceHidden)
        put("monthlyBudgetCents", preferences.monthlyBudgetCents)
        put("cloudAiEnabled", preferences.cloudAiEnabled)
        put("cloudModelName", preferences.cloudModelName)
        put("smartReceiptAiEnabled", preferences.smartReceiptAiEnabled)
        preferences.autoCaptureEnabled?.let { put("autoCaptureEnabled", it) }
        preferences.enabledPackages?.let { packages ->
            put("enabledPackages", JSONArray(packages.sorted()))
        }
        put("categoryHabits", JSONObject(preferences.categoryHabits))
        put("categoryHabitStrings", JSONObject(preferences.categoryHabitStrings))
        put(
            "categoryHabitStringSets",
            JSONObject().apply {
                preferences.categoryHabitStringSets.forEach { (key, values) ->
                    put(key, JSONArray(values.sorted()))
                }
            },
        )
        put("advisorFeedbacks", JSONObject(preferences.advisorFeedbacks))
    }

    suspend fun importPreferences(prefsObj: JSONObject) {
        val patch = parseAppSettingsPatch(prefsObj)
        appSettingsDataStore.restoreBackupSnapshot(patch)
        syncPlatformSideEffects(patch)

        if (prefsObj.has("monthlyBudgetCents") && !prefsObj.isNull("monthlyBudgetCents")) {
            budgetSettingsStore.setMonthlyBudget(prefsObj.optLong("monthlyBudgetCents", 0L).coerceAtLeast(0L))
        }
        importAiFlags(prefsObj)
        importAdvisorFeedbacks(prefsObj)
        importCategoryLearning(prefsObj)
        importAutoCapture(prefsObj)
    }

    private fun parseAppSettingsPatch(prefsObj: JSONObject): AppSettingsBackupPatch =
        AppSettingsBackupPatch(
            themeColor = prefsObj.optNonNullString("themeColor")?.trim()?.takeIf { it.isNotBlank() },
            themeMode = prefsObj.optNonNullString("themeMode")?.trim()?.takeIf { it in VALID_THEME_MODES },
            currencyCode = prefsObj.optNonNullString("currencyCode")
                ?.trim()
                ?.uppercase(Locale.ROOT)
                ?.takeIf { CURRENCY_CODE_REGEX.matches(it) },
            currencySymbolPosition = prefsObj.optNonNullString("currencySymbolPosition")
                ?.trim()
                ?.takeIf { it in VALID_SYMBOL_POSITIONS },
            currencyThousandSeparator = prefsObj.optNonNullString("currencyThousandSeparator")
                ?.trim()
                ?.takeIf { it in VALID_THOUSAND_SEPARATORS },
            appLanguage = prefsObj.optNonNullString("appLanguage")?.let(LocaleHelper::normalizeLanguageCode),
            liquidGlassEnabled = prefsObj.optBooleanOrNull("liquidGlassEnabled"),
            hapticFeedbackEnabled = prefsObj.optBooleanOrNull("hapticFeedbackEnabled"),
            dailyReminderEnabled = prefsObj.optBooleanOrNull("dailyReminderEnabled"),
            reminderHour = prefsObj.optIntOrNull("reminderHour")?.coerceIn(0, 23),
            reminderMinute = prefsObj.optIntOrNull("reminderMinute")?.coerceIn(0, 59),
            budgetAlertsEnabled = prefsObj.optBooleanOrNull("budgetAlertsEnabled"),
            weeklyDigestEnabled = prefsObj.optBooleanOrNull("weeklyDigestEnabled"),
            homeBackgroundPreset = prefsObj.optNonNullString("homeBackgroundPreset")
                ?.trim()
                ?.takeIf { it.isNotBlank() && it != CUSTOM_BG_PRESET },
            homeBackgroundBlurEnabled = prefsObj.optBooleanOrNull("homeBackgroundBlurEnabled"),
            homeSmartTipsDismissed = prefsObj.optBooleanOrNull("homeSmartTipsDismissed"),
            homeBalanceHidden = prefsObj.optBooleanOrNull("homeBalanceHidden"),
        )

    private suspend fun syncPlatformSideEffects(patch: AppSettingsBackupPatch) {
        patch.appLanguage?.let { lang ->
            runCatchingNonCancelable { LocaleHelper.applyLocaleAsync(context, lang) }
        }
        if (patch.dailyReminderEnabled != null || patch.reminderHour != null || patch.reminderMinute != null) {
            runCatchingNonCancelable {
                val effective = appSettingsDataStore.readBackupSnapshot()
                if (effective.dailyReminderEnabled) {
                    ReminderScheduler.scheduleDailyReminder(
                        context = context,
                        targetHour = effective.reminderHour,
                        targetMinute = effective.reminderMinute,
                    )
                } else {
                    ReminderScheduler.cancelDailyReminder(context)
                }
            }
        }
        patch.weeklyDigestEnabled?.let { enabled ->
            runCatchingNonCancelable {
                if (enabled) {
                    ReminderScheduler.scheduleWeeklyDigest(context)
                } else {
                    ReminderScheduler.cancelWeeklyDigest(context)
                }
            }
        }
    }

    private suspend fun importAiFlags(prefsObj: JSONObject) {
        prefsObj.optBooleanOrNull("cloudAiEnabled")?.let { aiSettingsDataStore.setCloudAiEnabled(it) }
        prefsObj.optNonNullString("cloudModelName")?.let { aiSettingsDataStore.setCloudModelName(it) }
        prefsObj.optBooleanOrNull("smartReceiptAiEnabled")?.let {
            aiSettingsDataStore.setSmartReceiptAiEnabled(it)
        }
    }

    private suspend fun importAdvisorFeedbacks(prefsObj: JSONObject) {
        if (!prefsObj.has("advisorFeedbacks") || prefsObj.isNull("advisorFeedbacks")) return
        val obj = prefsObj.optJSONObject("advisorFeedbacks") ?: return
        val map = buildMap {
            for (key in obj.keys()) {
                val value = obj.optInt(key, Int.MIN_VALUE)
                if (key.isNotBlank() && value != Int.MIN_VALUE) {
                    put(key, value)
                }
            }
        }
        advisorFeedbackStore.replaceAll(map)
    }

    private fun importCategoryLearning(prefsObj: JSONObject) {
        val hasHabits = prefsObj.has("categoryHabits") ||
            prefsObj.has("categoryHabitStrings") ||
            prefsObj.has("categoryHabitStringSets")
        if (!hasHabits) return

        val intEntries = buildMap {
            val obj = prefsObj.optJSONObject("categoryHabits")
            if (obj != null) {
                for (key in obj.keys()) {
                    val value = obj.optInt(key, Int.MIN_VALUE)
                    if (key.isNotBlank() && value != Int.MIN_VALUE) {
                        put(key, value)
                    }
                }
            }
        }
        val stringEntries = buildMap {
            val obj = prefsObj.optJSONObject("categoryHabitStrings")
            if (obj != null) {
                for (key in obj.keys()) {
                    val value = obj.optNonNullString(key)
                    if (key.isNotBlank() && value != null) {
                        put(key, value)
                    }
                }
            }
        }
        val stringSetEntries = buildMap {
            val obj = prefsObj.optJSONObject("categoryHabitStringSets")
            if (obj != null) {
                for (key in obj.keys()) {
                    val array = obj.optJSONArray(key)
                    if (key.isNotBlank() && array != null) {
                        put(key, array.toStringSet())
                    }
                }
            }
        }
        categoryLearningStore.replaceAll(
            CategoryLearningBackup(
                intEntries = intEntries,
                stringEntries = stringEntries,
                stringSetEntries = stringSetEntries,
            ),
        )
    }

    private suspend fun importAutoCapture(prefsObj: JSONObject) {
        val enabled = prefsObj.optBooleanOrNull("autoCaptureEnabled")
        val packages = if (prefsObj.has("enabledPackages") && !prefsObj.isNull("enabledPackages")) {
            prefsObj.optJSONArray("enabledPackages")?.toStringSet()
        } else {
            null
        }
        if (enabled != null || packages != null) {
            autoCaptureBackupBridge.restore(enabled = enabled, enabledPackages = packages)
        }
    }

    private suspend fun readAppSnapshotOrDefault(): AppSettingsBackupSnapshot =
        safeRead(
            AppSettingsBackupSnapshot(
                themeColor = "sand",
                themeMode = "system",
                currencyCode = "VND",
                currencySymbolPosition = "after",
                currencyThousandSeparator = "dot",
                appLanguage = "system",
                liquidGlassEnabled = false,
                hapticFeedbackEnabled = true,
                dailyReminderEnabled = true,
                reminderHour = 20,
                reminderMinute = 30,
                budgetAlertsEnabled = true,
                weeklyDigestEnabled = true,
                homeBackgroundPreset = "warm_silk",
                homeBackgroundBlurEnabled = false,
                homeSmartTipsDismissed = false,
                homeBalanceHidden = false,
            ),
        ) {
            appSettingsDataStore.readBackupSnapshot()
        }

    private suspend inline fun <T> safeRead(fallback: T, block: () -> T): T = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        fallback
    }

    private suspend inline fun runCatchingNonCancelable(block: () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Best-effort runtime sync in unit tests without WorkManager or Activity LocaleManager.
        }
    }

    private fun JSONObject.optNonNullString(key: String): String? =
        if (!has(key) || isNull(key)) null else optString(key).takeIf { it.isNotBlank() }

    private fun JSONObject.optBooleanOrNull(key: String): Boolean? =
        if (!has(key) || isNull(key)) null else optBoolean(key)

    private fun JSONObject.optIntOrNull(key: String): Int? =
        if (!has(key) || isNull(key)) null else opt(key)?.toString()?.toIntOrNull()

    private fun JSONArray.toStringSet(): Set<String> = buildSet {
        for (i in 0 until length()) {
            val value = optString(i)
            if (value.isNotBlank()) add(value)
        }
    }

    private companion object {
        val VALID_THEME_MODES = setOf("system", "light", "dark")
        val VALID_SYMBOL_POSITIONS = setOf("before", "after")
        val VALID_THOUSAND_SEPARATORS = setOf("dot", "comma")
        val CURRENCY_CODE_REGEX = Regex("^[A-Z]{3}$")
        const val CUSTOM_BG_PRESET = "custom"
    }
}
