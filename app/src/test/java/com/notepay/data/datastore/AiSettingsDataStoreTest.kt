package com.notepay.data.datastore

import com.google.common.truth.Truth.assertThat
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.notepay.data.security.JvmAesGcmSecretCipher
import com.notepay.data.security.SecretCipher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.cancelAndJoin
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AiSettingsDataStoreTest {
    private lateinit var dataStore: AiSettingsDataStore
    private lateinit var cipher: JvmAesGcmSecretCipher
    private lateinit var rawStore: DataStore<Preferences>

    @Before
    fun setup() {
        val context = RuntimeEnvironment.getApplication()
        cipher = JvmAesGcmSecretCipher()
        rawStore = PreferenceDataStoreFactory.create(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            produceFile = { context.preferencesDataStoreFile("notepay_ai_settings_${System.nanoTime()}") },
        )
        dataStore = AiSettingsDataStore(cipher, rawStore)
    }

    @Test
    fun `unsupported models automatically fallback to default model`() = runTest {
        listOf(
            "some-unknown-model" to AiSettingsDataStore.DEFAULT_MODEL,
            "gemini-3.1-flash-lite" to "gemini-3.1-flash-lite",
            "gemini-3-flash-preview" to "gemini-3-flash-preview",
            "gemini-3.8-flash" to "gemini-3.8-flash",
        ).forEach { (input, expected) ->
            dataStore.setCloudModelName(input)
            assertThat(dataStore.cloudModelName.first()).isEqualTo(expected)
        }
    }

    @Test
    fun `setGeminiApiKey trims and stores key or null if blank`() = runTest {
        listOf(
            "  AIzaSyD-12345  " to "AIzaSyD-12345",
            "   " to null,
            null to null,
        ).forEach { (input, expected) ->
            dataStore.setGeminiApiKey(input)
            assertThat(dataStore.geminiApiKey.first()).isEqualTo(expected)
        }
    }

    @Test
    fun `setGeminiApiKey stores encrypted value`() = runTest {
        dataStore.setGeminiApiKey("AIzaSyD-12345")
        val stored = rawStore.data.first()[stringPreferencesKey("gemini_api_key")]

        assertThat(stored).startsWith("enc:v1:")
        assertThat(stored).doesNotContain("AIzaSyD-12345")
        assertThat(dataStore.geminiApiKey.first()).isEqualTo("AIzaSyD-12345")
    }

    @Test
    fun `legacy plaintext key is emitted without changing disk`() = runTest {
        rawStore.edit { it[stringPreferencesKey("gemini_api_key")] = "AIzaLegacy" }
        dataStore = AiSettingsDataStore(cipher, rawStore)

        assertThat(dataStore.geminiApiKey.first()).isEqualTo("AIzaLegacy")
        assertThat(rawStore.data.first()[stringPreferencesKey("gemini_api_key")]).isEqualTo("AIzaLegacy")
    }

    @Test
    fun `legacy key migration is idempotent`() = runTest {
        rawStore.edit { it[stringPreferencesKey("gemini_api_key")] = "AIzaLegacy" }
        var encryptCount = 0
        val countingCipher = object : SecretCipher by cipher {
            override fun encrypt(plainText: String): String {
                encryptCount++
                return cipher.encrypt(plainText)
            }
        }
        dataStore = AiSettingsDataStore(countingCipher, rawStore)

        dataStore.migrateLegacyApiKeyIfNeeded()
        dataStore.migrateLegacyApiKeyIfNeeded()

        assertThat(encryptCount).isEqualTo(1)
        assertThat(rawStore.data.first()[stringPreferencesKey("gemini_api_key")]).startsWith("enc:v1:")
        assertThat(dataStore.geminiApiKey.first()).isEqualTo("AIzaLegacy")
    }

    @Test
    fun `failed legacy migration preserves plaintext key`() = runTest {
        rawStore.edit { it[stringPreferencesKey("gemini_api_key")] = "AIzaLegacy" }
        val failingCipher = object : SecretCipher by cipher {
            override fun encrypt(plainText: String): String = error("Keystore unavailable")
        }
        dataStore = AiSettingsDataStore(failingCipher, rawStore)

        dataStore.migrateLegacyApiKeyIfNeeded()

        assertThat(dataStore.geminiApiKey.first()).isEqualTo("AIzaLegacy")
        assertThat(rawStore.data.first()[stringPreferencesKey("gemini_api_key")]).isEqualTo("AIzaLegacy")
    }

    @Test
    fun `migration does not overwrite a newer saved key`() = runTest {
        rawStore.edit { it[stringPreferencesKey("gemini_api_key")] = "AIzaLegacy" }
        val encryptionStarted = CountDownLatch(1)
        val releaseEncryption = CountDownLatch(1)
        val blockingCipher = object : SecretCipher by cipher {
            override fun encrypt(plainText: String): String {
                if (plainText == "AIzaLegacy") {
                    encryptionStarted.countDown()
                    check(releaseEncryption.await(5, TimeUnit.SECONDS))
                }
                return cipher.encrypt(plainText)
            }
        }
        val migratingStore = AiSettingsDataStore(blockingCipher, rawStore)
        val migration = launch(Dispatchers.IO) { migratingStore.migrateLegacyApiKeyIfNeeded() }
        assertThat(encryptionStarted.await(5, TimeUnit.SECONDS)).isTrue()

        migratingStore.setGeminiApiKey("AIzaNew")
        releaseEncryption.countDown()
        migration.join()

        assertThat(migratingStore.geminiApiKey.first()).isEqualTo("AIzaNew")
    }

    @Test
    fun `encryption failure preserves previously saved key`() = runTest {
        dataStore.setGeminiApiKey("AIzaOld")
        val failingCipher = object : SecretCipher by cipher {
            override fun encrypt(plainText: String): String = error("Keystore unavailable")
        }
        val failingStore = AiSettingsDataStore(failingCipher, rawStore)

        val result = runCatching { failingStore.setGeminiApiKey("AIzaNew") }

        assertThat(result.isFailure).isTrue()
        assertThat(dataStore.geminiApiKey.first()).isEqualTo("AIzaOld")
    }

    @Test
    fun `unreadable versioned value is not exposed or overwritten`() = runTest {
        rawStore.edit { it[stringPreferencesKey("gemini_api_key")] = "enc:v2:opaque" }

        assertThat(dataStore.geminiApiKey.first()).isNull()
        assertThat(rawStore.data.first()[stringPreferencesKey("gemini_api_key")]).isEqualTo("enc:v2:opaque")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `concurrent key saves persist in request order`() = runTest {
        val firstEncryptionStarted = CountDownLatch(1)
        val releaseFirstEncryption = CountDownLatch(1)
        val orderedCipher = object : SecretCipher by cipher {
            override fun encrypt(plainText: String): String {
                if (plainText == "AIzaFirst") {
                    firstEncryptionStarted.countDown()
                    check(releaseFirstEncryption.await(5, TimeUnit.SECONDS))
                }
                return cipher.encrypt(plainText)
            }
        }
        val orderedStore = AiSettingsDataStore(orderedCipher, rawStore)
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val first = launch(dispatcher) { orderedStore.setGeminiApiKey("AIzaFirst") }
        assertThat(firstEncryptionStarted.await(5, TimeUnit.SECONDS)).isTrue()
        val second = launch(dispatcher) { orderedStore.setGeminiApiKey("AIzaSecond") }
        releaseFirstEncryption.countDown()

        first.join()
        second.join()
        assertThat(orderedStore.geminiApiKey.first()).isEqualTo("AIzaSecond")
    }

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `receipt pilot needs two local choices and debug kill can only deny`() = runTest {
        dataStore = AiSettingsDataStore(cipher, rawStore, smartReceiptFallbackAllowed = true)
        assertThat(dataStore.cloudAiEnabled.first()).isFalse()
        assertThat(dataStore.smartReceiptConsentRevision.first()).isNull()

        dataStore.setSmartReceiptAiEnabled(true)
        assertThat(dataStore.smartReceiptConsentRevision.first()).isNull()
        dataStore.setCloudAiEnabled(true)
        val subscribedRevision = dataStore.smartReceiptConsentRevision.first()
        assertThat(subscribedRevision).isNotNull()

        val qaDisabled = AiSettingsDataStore(cipher, rawStore, smartReceiptFallbackAllowed = false)
        assertThat(qaDisabled.smartReceiptConsentRevision.first()).isNull()
        assertThat(qaDisabled.cloudAiEnabled.first()).isTrue()
        assertThat(qaDisabled.smartReceiptAiEnabled.first()).isTrue()

        dataStore.setCloudAiEnabled(false)
        assertThat(dataStore.smartReceiptConsentRevision.first()).isNull()
        dataStore.setCloudAiEnabled(true)
        assertThat(dataStore.smartReceiptConsentRevision.first()).isNotEqualTo(subscribedRevision)
    }

    @Test
    fun `receipt consent changes persist across reopening the same settings file`() = runTest {
        val file = temporaryFolder.newFile("receipt.preferences_pb")
        val initialJob = SupervisorJob()
        val restartJob = SupervisorJob()
        try {
            val initial = PreferenceDataStoreFactory.create(
                scope = CoroutineScope(initialJob + Dispatchers.IO),
                produceFile = { file },
            )
            val installed = AiSettingsDataStore(cipher, initial, smartReceiptFallbackAllowed = true)
            installed.setCloudAiEnabled(true)
            installed.setSmartReceiptAiEnabled(true)
            val granted = installed.smartReceiptConsentRevision.first()
            assertThat(granted).isNotNull()
            installed.setSmartReceiptAiEnabled(false)
            initialJob.cancelAndJoin()

            val reopened = PreferenceDataStoreFactory.create(
                scope = CoroutineScope(restartJob + Dispatchers.IO),
                produceFile = { file },
            )
            val restarted = AiSettingsDataStore(cipher, reopened, smartReceiptFallbackAllowed = true)
            assertThat(restarted.cloudAiEnabled.first()).isTrue()
            assertThat(restarted.smartReceiptConsentRevision.first()).isNull()
            restarted.setSmartReceiptAiEnabled(true)
            assertThat(restarted.smartReceiptConsentRevision.first()).isNotEqualTo(granted)
        } finally {
            initialJob.cancelAndJoin()
            restartJob.cancelAndJoin()
        }
    }

    @Test
    fun `smartReceiptAiEnabled defaults to false and persists opt-in`() = runTest {
        assertThat(dataStore.smartReceiptAiEnabled.first()).isFalse()

        dataStore.setSmartReceiptAiEnabled(true)
        assertThat(dataStore.smartReceiptAiEnabled.first()).isTrue()

        dataStore.setSmartReceiptAiEnabled(false)
        assertThat(dataStore.smartReceiptAiEnabled.first()).isFalse()
    }
}
