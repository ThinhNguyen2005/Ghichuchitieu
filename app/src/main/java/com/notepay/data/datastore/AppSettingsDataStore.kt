package com.notepay.data.datastore

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.SharedPreferencesMigration
import androidx.datastore.preferences.preferencesDataStore
import com.notepay.core.platform.OsCompatHelper
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

private val Context.appSettingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "notepay_app_settings",
    produceMigrations = { context ->
        listOf(
            SharedPreferencesMigration(context, "notepay_settings")
        )
    }
)

@Singleton
class AppSettingsDataStore internal constructor(
    private val dataStore: DataStore<Preferences>,
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
    ) : this(context.appSettingsDataStore)

    companion object {
        val KEY_LIQUID_GLASS_ENABLED = booleanPreferencesKey("liquid_glass_enabled")
        val KEY_HAPTIC_FEEDBACK_ENABLED = booleanPreferencesKey("haptic_feedback_enabled")
        val KEY_DAILY_REMINDER_ENABLED = booleanPreferencesKey("daily_reminder_enabled")
        val KEY_DAILY_REMINDER_HOUR = intPreferencesKey("daily_reminder_hour")
        val KEY_DAILY_REMINDER_MINUTE = intPreferencesKey("daily_reminder_minute")

        val KEY_BUDGET_ALERTS_ENABLED = booleanPreferencesKey("budget_alerts_enabled")
        val KEY_WEEKLY_DIGEST_ENABLED = booleanPreferencesKey("weekly_digest_enabled")
        val KEY_LAST_NOTIFIED_BUDGET_MONTH = stringPreferencesKey("last_notified_budget_month")
        val KEY_LAST_NOTIFIED_BUDGET_THRESHOLD = intPreferencesKey("last_notified_budget_threshold")
        val KEY_BUDGET_ALERT_STATE_MAP = stringPreferencesKey("budget_alert_state_map")
        private const val LEGACY_BUDGET_SCOPE_KEY = "global"
        private val budgetAlertMapSerializer = MapSerializer(String.serializer(), String.serializer())

        val KEY_CURRENCY_CODE = stringPreferencesKey("currency_code")
        val KEY_CURRENCY_SYMBOL_POSITION = stringPreferencesKey("currency_symbol_position")
        val KEY_CURRENCY_THOUSAND_SEPARATOR = stringPreferencesKey("currency_thousand_separator")
        val KEY_APP_LANGUAGE = stringPreferencesKey("app_language")
        val KEY_THEME_MODE = stringPreferencesKey("theme_mode")
        val KEY_THEME_COLOR = stringPreferencesKey("theme_color")
        val KEY_HAS_SEEN_WELCOME = booleanPreferencesKey("has_seen_welcome")
        val KEY_HOME_SMART_TIPS_DISMISSED = booleanPreferencesKey("home_smart_tips_dismissed")
        val KEY_HOME_SMART_TIP_ROTATION = intPreferencesKey("home_smart_tip_rotation")
        val KEY_HOME_BACKGROUND_PRESET = stringPreferencesKey("home_background_preset")
        val KEY_HOME_BACKGROUND_IMAGE_PATH = stringPreferencesKey("home_background_image_path")
        val KEY_HOME_BACKGROUND_BLUR_ENABLED = booleanPreferencesKey("home_background_blur_enabled")
        val KEY_HOME_BALANCE_HIDDEN = booleanPreferencesKey("home_balance_hidden")
        val KEY_SEASONAL_THEMES_ENABLED = booleanPreferencesKey("seasonal_themes_enabled")
    }

    val hasSeenWelcome: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[KEY_HAS_SEEN_WELCOME] ?: false
    }

    suspend fun setHasSeenWelcome(hasSeen: Boolean) {
        dataStore.edit { preferences ->
            preferences[KEY_HAS_SEEN_WELCOME] = hasSeen
        }
    }

    val budgetAlertsEnabled: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[KEY_BUDGET_ALERTS_ENABLED] ?: true
    }

    suspend fun setBudgetAlertsEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[KEY_BUDGET_ALERTS_ENABLED] = enabled
        }
    }

    val weeklyDigestEnabled: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[KEY_WEEKLY_DIGEST_ENABLED] ?: true
    }

    suspend fun setWeeklyDigestEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[KEY_WEEKLY_DIGEST_ENABLED] = enabled
        }
    }

    val lastNotifiedBudgetMonth: Flow<String?> = dataStore.data.map { preferences ->
        preferences[KEY_LAST_NOTIFIED_BUDGET_MONTH]
    }

    val lastNotifiedBudgetThreshold: Flow<Int> = dataStore.data.map { preferences ->
        preferences[KEY_LAST_NOTIFIED_BUDGET_THRESHOLD] ?: 0
    }

    suspend fun getBudgetAlertThreshold(scopeKey: String, monthKey: String): Int {
        val preferences = dataStore.data.first()
        val stateMap = decodeBudgetAlertStateMap(preferences[KEY_BUDGET_ALERT_STATE_MAP])
        val scopedEntry = stateMap[scopeKey]
        if (scopedEntry != null) {
            val separatorIdx = scopedEntry.lastIndexOf(':')
            if (separatorIdx <= 0) return 0
            val storedMonth = scopedEntry.substring(0, separatorIdx)
            return if (storedMonth == monthKey) {
                scopedEntry.substring(separatorIdx + 1).toIntOrNull() ?: 0
            } else {
                0
            }
        }
        val isLegacyGlobalMatch = scopeKey == LEGACY_BUDGET_SCOPE_KEY &&
            preferences[KEY_LAST_NOTIFIED_BUDGET_MONTH] == monthKey
        return if (isLegacyGlobalMatch) preferences[KEY_LAST_NOTIFIED_BUDGET_THRESHOLD] ?: 0 else 0
    }

    suspend fun recordBudgetAlertNotification(scopeKey: String, monthKey: String, threshold: Int) {
        dataStore.edit { preferences ->
            val updated = decodeBudgetAlertStateMap(preferences[KEY_BUDGET_ALERT_STATE_MAP]).toMutableMap()
            updated[scopeKey] = "$monthKey:$threshold"
            preferences[KEY_BUDGET_ALERT_STATE_MAP] = Json.encodeToString(budgetAlertMapSerializer, updated)
            if (scopeKey == LEGACY_BUDGET_SCOPE_KEY) {
                preferences[KEY_LAST_NOTIFIED_BUDGET_MONTH] = monthKey
                preferences[KEY_LAST_NOTIFIED_BUDGET_THRESHOLD] = threshold
            }
        }
    }

    suspend fun recordBudgetAlertNotification(monthKey: String, threshold: Int) {
        recordBudgetAlertNotification(LEGACY_BUDGET_SCOPE_KEY, monthKey, threshold)
    }

    private fun decodeBudgetAlertStateMap(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            Json.decodeFromString(budgetAlertMapSerializer, raw)
        }.getOrDefault(emptyMap())
    }

    /**
     * Trạng thái bật/tắt hiệu ứng Liquid Glass.
     * Mặc định bật khi thiết bị hỗ trợ Liquid Glass trên thanh điều hướng.
     */
    val liquidGlassEnabled: Flow<Boolean> = dataStore.data.map { preferences ->
        val defaultVal = OsCompatHelper.supportsLiquidGlass()
        preferences[KEY_LIQUID_GLASS_ENABLED] ?: defaultVal
    }

    suspend fun setLiquidGlassEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[KEY_LIQUID_GLASS_ENABLED] = enabled
        }
    }

    val hapticFeedbackEnabled: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[KEY_HAPTIC_FEEDBACK_ENABLED] ?: true
    }

    suspend fun setHapticFeedbackEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[KEY_HAPTIC_FEEDBACK_ENABLED] = enabled
        }
    }

    val dailyReminderEnabled: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[KEY_DAILY_REMINDER_ENABLED] ?: true
    }

    suspend fun setDailyReminderEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[KEY_DAILY_REMINDER_ENABLED] = enabled
        }
    }

    val reminderHour: Flow<Int> = dataStore.data.map { preferences ->
        preferences[KEY_DAILY_REMINDER_HOUR] ?: 20
    }

    val reminderMinute: Flow<Int> = dataStore.data.map { preferences ->
        preferences[KEY_DAILY_REMINDER_MINUTE] ?: 30
    }

    suspend fun setReminderTime(hour: Int, minute: Int) {
        dataStore.edit { preferences ->
            preferences[KEY_DAILY_REMINDER_HOUR] = hour
            preferences[KEY_DAILY_REMINDER_MINUTE] = minute
        }
    }

    val currencyCode: Flow<String> = dataStore.data.map { preferences ->
        preferences[KEY_CURRENCY_CODE] ?: "VND"
    }

    suspend fun setCurrencyCode(code: String) {
        dataStore.edit { preferences ->
            preferences[KEY_CURRENCY_CODE] = code
        }
    }

    val currencySymbolPosition: Flow<String> = dataStore.data.map { preferences ->
        preferences[KEY_CURRENCY_SYMBOL_POSITION] ?: "after"
    }

    suspend fun setCurrencySymbolPosition(position: String) {
        dataStore.edit { preferences ->
            preferences[KEY_CURRENCY_SYMBOL_POSITION] = position
        }
    }

    val currencyThousandSeparator: Flow<String> = dataStore.data.map { preferences ->
        preferences[KEY_CURRENCY_THOUSAND_SEPARATOR] ?: "dot"
    }

    suspend fun setCurrencyThousandSeparator(separator: String) {
        dataStore.edit { preferences ->
            preferences[KEY_CURRENCY_THOUSAND_SEPARATOR] = separator
        }
    }

    val appLanguage: Flow<String> = dataStore.data.map { preferences ->
        preferences[KEY_APP_LANGUAGE] ?: "system"
    }

    suspend fun setAppLanguage(language: String) {
        dataStore.edit { preferences ->
            preferences[KEY_APP_LANGUAGE] = language
        }
    }

    val themeMode: Flow<String> = dataStore.data.map { preferences ->
        preferences[KEY_THEME_MODE] ?: "system"
    }

    suspend fun setThemeMode(mode: String) {
        dataStore.edit { preferences ->
            preferences[KEY_THEME_MODE] = mode
        }
    }

    val themeColor: Flow<String> = dataStore.data.map { preferences ->
        preferences[KEY_THEME_COLOR] ?: "sand"
    }

    suspend fun setThemeColor(color: String) {
        dataStore.edit { preferences ->
            preferences[KEY_THEME_COLOR] = color
        }
    }

    val homeSmartTipsDismissed: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[KEY_HOME_SMART_TIPS_DISMISSED] ?: false
    }

    suspend fun setHomeSmartTipsDismissed(dismissed: Boolean) {
        dataStore.edit { preferences ->
            preferences[KEY_HOME_SMART_TIPS_DISMISSED] = dismissed
        }
    }

    val homeSmartTipRotation: Flow<Int> = dataStore.data.map { preferences ->
        preferences[KEY_HOME_SMART_TIP_ROTATION] ?: 0
    }

    suspend fun incrementHomeSmartTipRotation() {
        dataStore.edit { preferences ->
            val current = preferences[KEY_HOME_SMART_TIP_ROTATION] ?: 0
            preferences[KEY_HOME_SMART_TIP_ROTATION] = current + 1
        }
    }

    val homeBackgroundPreset: Flow<String> = dataStore.data.map { preferences ->
        preferences[KEY_HOME_BACKGROUND_PRESET] ?: "warm_silk"
    }

    suspend fun setHomeBackgroundPreset(presetId: String) {
        dataStore.edit { preferences ->
            preferences[KEY_HOME_BACKGROUND_PRESET] = presetId
        }
    }

    val homeBackgroundImagePath: Flow<String?> = dataStore.data.map { preferences ->
        preferences[KEY_HOME_BACKGROUND_IMAGE_PATH]
    }

    suspend fun setHomeBackgroundCustomImage(path: String?) {
        dataStore.edit { preferences ->
            if (path != null) {
                preferences[KEY_HOME_BACKGROUND_IMAGE_PATH] = path
                preferences[KEY_HOME_BACKGROUND_PRESET] = "custom"
            } else {
                preferences.remove(KEY_HOME_BACKGROUND_IMAGE_PATH)
                if (preferences[KEY_HOME_BACKGROUND_PRESET] == "custom") {
                    preferences[KEY_HOME_BACKGROUND_PRESET] = "warm_silk"
                }
            }
        }
    }

    val homeBackgroundBlurEnabled: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[KEY_HOME_BACKGROUND_BLUR_ENABLED] ?: false
    }

    suspend fun setHomeBackgroundBlurEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[KEY_HOME_BACKGROUND_BLUR_ENABLED] = enabled
        }
    }

    val seasonalThemesEnabled: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[KEY_SEASONAL_THEMES_ENABLED] ?: true
    }

    suspend fun setSeasonalThemesEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[KEY_SEASONAL_THEMES_ENABLED] = enabled
        }
    }

    val homeBalanceHidden: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[KEY_HOME_BALANCE_HIDDEN] ?: false
    }

    suspend fun setHomeBalanceHidden(hidden: Boolean) {
        dataStore.edit { preferences ->
            preferences[KEY_HOME_BALANCE_HIDDEN] = hidden
        }
    }

    suspend fun readBackupSnapshot(): AppSettingsBackupSnapshot {
        val prefs = dataStore.data.first()
        val storedPreset = prefs[KEY_HOME_BACKGROUND_PRESET] ?: "warm_silk"
        return AppSettingsBackupSnapshot(
            themeColor = prefs[KEY_THEME_COLOR] ?: "sand",
            themeMode = prefs[KEY_THEME_MODE] ?: "system",
            currencyCode = prefs[KEY_CURRENCY_CODE] ?: "VND",
            currencySymbolPosition = prefs[KEY_CURRENCY_SYMBOL_POSITION] ?: "after",
            currencyThousandSeparator = prefs[KEY_CURRENCY_THOUSAND_SEPARATOR] ?: "dot",
            appLanguage = prefs[KEY_APP_LANGUAGE] ?: "system",
            liquidGlassEnabled = prefs[KEY_LIQUID_GLASS_ENABLED] ?: OsCompatHelper.supportsLiquidGlass(),
            hapticFeedbackEnabled = prefs[KEY_HAPTIC_FEEDBACK_ENABLED] ?: true,
            dailyReminderEnabled = prefs[KEY_DAILY_REMINDER_ENABLED] ?: true,
            reminderHour = prefs[KEY_DAILY_REMINDER_HOUR] ?: 20,
            reminderMinute = prefs[KEY_DAILY_REMINDER_MINUTE] ?: 30,
            budgetAlertsEnabled = prefs[KEY_BUDGET_ALERTS_ENABLED] ?: true,
            weeklyDigestEnabled = prefs[KEY_WEEKLY_DIGEST_ENABLED] ?: true,
            // Custom photo paths point to device-local private storage and cannot transfer across devices.
            homeBackgroundPreset = if (storedPreset == "custom") "warm_silk" else storedPreset,
            homeBackgroundBlurEnabled = prefs[KEY_HOME_BACKGROUND_BLUR_ENABLED] ?: false,
            homeSmartTipsDismissed = prefs[KEY_HOME_SMART_TIPS_DISMISSED] ?: false,
            homeBalanceHidden = prefs[KEY_HOME_BALANCE_HIDDEN] ?: false,
        )
    }

    suspend fun restoreBackupSnapshot(patch: AppSettingsBackupPatch) {
        dataStore.edit { prefs ->
            patch.themeColor?.let { prefs[KEY_THEME_COLOR] = it }
            patch.themeMode?.let { prefs[KEY_THEME_MODE] = it }
            patch.currencyCode?.let { prefs[KEY_CURRENCY_CODE] = it }
            patch.currencySymbolPosition?.let { prefs[KEY_CURRENCY_SYMBOL_POSITION] = it }
            patch.currencyThousandSeparator?.let { prefs[KEY_CURRENCY_THOUSAND_SEPARATOR] = it }
            patch.appLanguage?.let { prefs[KEY_APP_LANGUAGE] = it }
            patch.liquidGlassEnabled?.let { prefs[KEY_LIQUID_GLASS_ENABLED] = it }
            patch.hapticFeedbackEnabled?.let { prefs[KEY_HAPTIC_FEEDBACK_ENABLED] = it }
            patch.dailyReminderEnabled?.let { prefs[KEY_DAILY_REMINDER_ENABLED] = it }
            patch.reminderHour?.let { prefs[KEY_DAILY_REMINDER_HOUR] = it }
            patch.reminderMinute?.let { prefs[KEY_DAILY_REMINDER_MINUTE] = it }
            patch.budgetAlertsEnabled?.let { prefs[KEY_BUDGET_ALERTS_ENABLED] = it }
            patch.weeklyDigestEnabled?.let { prefs[KEY_WEEKLY_DIGEST_ENABLED] = it }
            patch.homeBackgroundPreset?.let { preset ->
                prefs[KEY_HOME_BACKGROUND_PRESET] = preset
                if (preset != "custom") {
                    prefs.remove(KEY_HOME_BACKGROUND_IMAGE_PATH)
                }
            }
            patch.homeBackgroundBlurEnabled?.let { prefs[KEY_HOME_BACKGROUND_BLUR_ENABLED] = it }
            patch.homeSmartTipsDismissed?.let { prefs[KEY_HOME_SMART_TIPS_DISMISSED] = it }
            patch.homeBalanceHidden?.let { prefs[KEY_HOME_BALANCE_HIDDEN] = it }
        }
    }
}

data class AppSettingsBackupSnapshot(
    val themeColor: String,
    val themeMode: String,
    val currencyCode: String,
    val currencySymbolPosition: String,
    val currencyThousandSeparator: String,
    val appLanguage: String,
    val liquidGlassEnabled: Boolean,
    val hapticFeedbackEnabled: Boolean,
    val dailyReminderEnabled: Boolean,
    val reminderHour: Int,
    val reminderMinute: Int,
    val budgetAlertsEnabled: Boolean,
    val weeklyDigestEnabled: Boolean,
    val homeBackgroundPreset: String,
    val homeBackgroundBlurEnabled: Boolean,
    val homeSmartTipsDismissed: Boolean,
    val homeBalanceHidden: Boolean,
)

data class AppSettingsBackupPatch(
    val themeColor: String? = null,
    val themeMode: String? = null,
    val currencyCode: String? = null,
    val currencySymbolPosition: String? = null,
    val currencyThousandSeparator: String? = null,
    val appLanguage: String? = null,
    val liquidGlassEnabled: Boolean? = null,
    val hapticFeedbackEnabled: Boolean? = null,
    val dailyReminderEnabled: Boolean? = null,
    val reminderHour: Int? = null,
    val reminderMinute: Int? = null,
    val budgetAlertsEnabled: Boolean? = null,
    val weeklyDigestEnabled: Boolean? = null,
    val homeBackgroundPreset: String? = null,
    val homeBackgroundBlurEnabled: Boolean? = null,
    val homeSmartTipsDismissed: Boolean? = null,
    val homeBalanceHidden: Boolean? = null,
)
