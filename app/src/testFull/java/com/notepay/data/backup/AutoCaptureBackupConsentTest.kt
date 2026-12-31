package com.notepay.data.backup

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.google.common.truth.Truth.assertThat
import com.notepay.data.datastore.AdvisorFeedbackStore
import com.notepay.data.datastore.AiSettingsDataStore
import com.notepay.data.datastore.AppSettingsDataStore
import com.notepay.data.datastore.AutoCaptureSettingsStore
import com.notepay.data.datastore.BudgetSettingsStore
import com.notepay.data.datastore.CategoryLearningStoreImpl
import com.notepay.data.datastore.KnownBankApps
import com.notepay.data.security.JvmAesGcmSecretCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The Full flavor owns a real store; imports must not grant or revoke device-local settings. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AutoCaptureBackupConsentTest {
    @get:Rule val files = TemporaryFolder()

    @Test
    fun backupNeverGrantsOrRevokesFullNotificationCapture() = runBlocking {
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        try {
            val context = RuntimeEnvironment.getApplication()
            val captureData = PreferenceDataStoreFactory.create(scope = scope) {
                files.root.resolve("capture.preferences_pb")
            }
            val capture = AutoCaptureSettingsStore(captureData)
            val preferences = BackupPreferencesStore(
                appSettingsDataStore = AppSettingsDataStore(PreferenceDataStoreFactory.create(scope = scope) {
                    files.root.resolve("app.preferences_pb")
                }),
                budgetSettingsStore = BudgetSettingsStore(context),
                aiSettingsDataStore = AiSettingsDataStore(JvmAesGcmSecretCipher(), PreferenceDataStoreFactory.create(scope = scope) {
                    files.root.resolve("ai.preferences_pb")
                }),
                advisorFeedbackStore = AdvisorFeedbackStore(context),
                categoryLearningStore = CategoryLearningStoreImpl(context),
                context = context,
            )
            assertThat(capture.settings.first().autoCaptureEnabled).isFalse()
            assertThat(capture.settings.first().enabledPackages).contains(KnownBankApps.TPBANK_PACKAGE)
            capture.setPackageEnabled(KnownBankApps.TPBANK_PACKAGE, false)
            for (installed in listOf(false, true)) {
                capture.setAutoCaptureEnabled(installed)
                val before = capture.settings.first()
                assertThat(before.enabledPackages).doesNotContain(KnownBankApps.TPBANK_PACKAGE)
                val portable = preferences.serializePreferences(preferences.exportPreferences())
                assertThat(portable.has("autoCaptureEnabled")).isFalse()
                assertThat(portable.has("enabledPackages")).isFalse()

                preferences.importPreferences(JSONObject()
                    .put("autoCaptureEnabled", !installed)
                    .put("autoCaptureConsentVersion", 1)
                    .put("auto_capture_local_consent_version", 1)
                    .put("enabledPackages", JSONArray().put(KnownBankApps.TPBANK_PACKAGE)))

                assertThat(capture.settings.first()).isEqualTo(before)
                assertThat(AutoCaptureSettingsStore(captureData).settings.first()).isEqualTo(before)
            }
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun legacyCaptureTrueRequiresExplicitLocalConfirmationAndPreservesSourcesAfterRestart() = runBlocking {
        val jobs = List(3) { SupervisorJob() }
        val file = files.root.resolve("legacy-capture.preferences_pb")
        try {
            fun open(index: Int) = PreferenceDataStoreFactory.create(
                scope = CoroutineScope(jobs[index] + Dispatchers.IO),
                produceFile = { file },
            )
            val legacy = open(0)
            val enabledKey = booleanPreferencesKey("auto_capture_enabled")
            legacy.edit {
                it[enabledKey] = true
                it[stringSetPreferencesKey("enabled_auto_capture_packages")] = setOf(KnownBankApps.TPBANK_PACKAGE)
            }
            val installed = AutoCaptureSettingsStore(legacy)
            val sources = installed.settings.first().enabledPackages
            assertThat(sources).contains(KnownBankApps.TPBANK_PACKAGE)
            assertThat(installed.settings.first().autoCaptureEnabled).isFalse()
            installed.setPackageEnabled(KnownBankApps.VCB_PACKAGE, true)
            val changedSources = installed.settings.first().enabledPackages
            assertThat(changedSources).contains(KnownBankApps.VCB_PACKAGE)
            assertThat(changedSources).contains(KnownBankApps.TPBANK_PACKAGE)
            assertThat(installed.settings.first().autoCaptureEnabled).isFalse()
            assertThat(legacy.data.first()[enabledKey]).isTrue()
            jobs[0].cancelAndJoin()

            val reopened = AutoCaptureSettingsStore(open(1))
            assertThat(reopened.settings.first().enabledPackages).isEqualTo(changedSources)
            assertThat(reopened.settings.first().autoCaptureEnabled).isFalse()
            reopened.setAutoCaptureEnabled(true)
            assertThat(reopened.settings.first().autoCaptureEnabled).isTrue()
            jobs[1].cancelAndJoin()

            val restarted = AutoCaptureSettingsStore(open(2))
            assertThat(restarted.settings.first().autoCaptureEnabled).isTrue()
            assertThat(restarted.settings.first().enabledPackages).isEqualTo(changedSources)
            restarted.setAutoCaptureEnabled(false)
            assertThat(restarted.settings.first().autoCaptureEnabled).isFalse()
            assertThat(restarted.settings.first().enabledPackages).isEqualTo(changedSources)
        } finally {
            jobs.forEach { it.cancelAndJoin() }
        }
    }

}
