package com.notepay.data.datastore

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.notepay.data.security.SecretCipher
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

private val Context.aiSettingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "notepay_ai_settings")

@Singleton
class AiSettingsDataStore internal constructor(
    private val secretCipher: SecretCipher,
    private val dataStore: DataStore<Preferences>,
) {
    private val migrationMutex = Mutex()
    @Inject
    constructor(
        @ApplicationContext context: Context,
        secretCipher: SecretCipher,
    ) : this(secretCipher, context.aiSettingsDataStore)

    companion object {
        val KEY_GEMINI_API_KEY = stringPreferencesKey("gemini_api_key")
        val KEY_CLOUD_AI_ENABLED = booleanPreferencesKey("cloud_ai_enabled")
        val KEY_CLOUD_MODEL_NAME = stringPreferencesKey("cloud_model_name")
        val KEY_SMART_RECEIPT_AI_ENABLED = booleanPreferencesKey("smart_receipt_ai_enabled")

        const val DEFAULT_MODEL = "gemini-3.6-flash"
        private const val ENCRYPTED_MARKER = "enc:"

        val AVAILABLE_MODELS = listOf(
            "gemini-3.6-flash",
            "gemini-3.8-flash",
            "gemini-3.1-flash-lite",
            "gemini-3.1-flash-lite-preview",
            "gemini-3-flash-preview",
            "gemini-2.5-flash",
            "gemini-2.5-flash-lite",
        )
    }

    val geminiApiKey: Flow<String?> = dataStore.data.map { preferences ->
        val stored = preferences[KEY_GEMINI_API_KEY]?.takeIf { it.isNotBlank() } ?: return@map null
        when {
            secretCipher.isEncrypted(stored) -> secretCipher.decrypt(stored)
            stored.startsWith(ENCRYPTED_MARKER) -> null
            else -> stored
        }
    }.flowOn(Dispatchers.IO)

    suspend fun migrateLegacyApiKeyIfNeeded() = withContext(Dispatchers.IO) {
        migrationMutex.withLock {
            val stored = dataStore.data.first()[KEY_GEMINI_API_KEY]
                ?.takeIf { it.isNotBlank() && !it.startsWith(ENCRYPTED_MARKER) }
                ?: return@withLock
            val encrypted = try {
                secretCipher.encrypt(stored)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@withLock
            }
            dataStore.edit { current ->
                if (current[KEY_GEMINI_API_KEY] == stored) {
                    current[KEY_GEMINI_API_KEY] = encrypted
                }
            }
        }
    }

    val cloudAiEnabled: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[KEY_CLOUD_AI_ENABLED] ?: true
    }

    val cloudModelName: Flow<String> = dataStore.data.map { preferences ->
        val saved = preferences[KEY_CLOUD_MODEL_NAME]?.trim()
        if (saved.isNullOrBlank() || !AVAILABLE_MODELS.contains(saved)) {
            DEFAULT_MODEL
        } else {
            saved
        }
    }

    val smartReceiptAiEnabled: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[KEY_SMART_RECEIPT_AI_ENABLED] ?: false
    }

    suspend fun setGeminiApiKey(apiKey: String?) {
        val trimmed = apiKey?.trim()
        dataStore.edit { preferences ->
            val encrypted = trimmed?.takeIf { it.isNotBlank() }?.let {
                withContext(Dispatchers.IO) { secretCipher.encrypt(it) }
            }
            if (encrypted == null) {
                preferences.remove(KEY_GEMINI_API_KEY)
            } else {
                preferences[KEY_GEMINI_API_KEY] = encrypted
            }
        }
    }

    suspend fun setCloudAiEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[KEY_CLOUD_AI_ENABLED] = enabled
        }
    }

    suspend fun setCloudModelName(model: String) {
        dataStore.edit { preferences ->
            val trimmed = model.trim()
            preferences[KEY_CLOUD_MODEL_NAME] = if (trimmed.isBlank() || !AVAILABLE_MODELS.contains(trimmed)) {
                DEFAULT_MODEL
            } else {
                trimmed
            }
        }
    }

    suspend fun setSmartReceiptAiEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[KEY_SMART_RECEIPT_AI_ENABLED] = enabled
        }
    }
}
