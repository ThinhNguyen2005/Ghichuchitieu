package com.notepay.data.remote.supabase

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.notepay.core.common.AppLogger
import com.notepay.data.security.SecretCipher
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.jan.supabase.auth.SessionManager
import io.github.jan.supabase.auth.user.UserSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

private val Context.supabaseSessionDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "supabase_auth_session",
)

/**
 * Hardware-backed encrypted [SessionManager] for Supabase Auth sessions.
 * Stores AES-GCM ciphertext in a dedicated Preferences DataStore excluded from cloud/D2D backup.
 */
@Singleton
class EncryptedSupabaseSessionManager internal constructor(
    private val secretCipher: SecretCipher,
    private val dataStore: DataStore<Preferences>,
) : SessionManager {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        secretCipher: SecretCipher,
    ) : this(secretCipher, context.supabaseSessionDataStore)

    private val sessionJson = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    override suspend fun saveSession(session: UserSession) {
        val encoded = sessionJson.encodeToString(UserSession.serializer(), session)
        val encrypted = withContext(Dispatchers.IO) {
            secretCipher.encrypt(encoded)
        }
        dataStore.edit { preferences ->
            preferences[KEY_ENCRYPTED_SESSION] = encrypted
        }
    }

    override suspend fun loadSession(): UserSession? {
        val stored = dataStore.data.first()[KEY_ENCRYPTED_SESSION]
        if (stored.isNullOrBlank()) return null

        val decrypted = try {
            withContext(Dispatchers.IO) {
                if (secretCipher.isEncrypted(stored)) {
                    secretCipher.decrypt(stored)
                } else {
                    null
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AppLogger.w(TAG, "Failed to decrypt Supabase session: ${error::class.simpleName}")
            null
        }

        if (decrypted.isNullOrBlank()) {
            deleteSession()
            return null
        }

        return try {
            sessionJson.decodeFromString(UserSession.serializer(), decrypted)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AppLogger.w(TAG, "Failed to decode Supabase session: ${error::class.simpleName}")
            deleteSession()
            null
        }
    }

    override suspend fun deleteSession() {
        dataStore.edit { preferences ->
            preferences.remove(KEY_ENCRYPTED_SESSION)
        }
    }

    suspend fun bindAccounts(firebaseUid: String, supabaseUid: String) {
        require(firebaseUid.isNotBlank() && supabaseUid.isNotBlank())
        require('\n' !in firebaseUid && '\n' !in supabaseUid)
        val encrypted = withContext(Dispatchers.IO) { secretCipher.encrypt("$firebaseUid\n$supabaseUid") }
        dataStore.edit { it[KEY_ACCOUNT_BINDING] = encrypted }
    }

    suspend fun clearAccountBinding() {
        dataStore.edit { it.remove(KEY_ACCOUNT_BINDING) }
    }

    suspend fun getBoundOwner(firebaseUid: String): String? {
        val stored = dataStore.data.first()[KEY_ACCOUNT_BINDING] ?: return null
        val plain = try {
            withContext(Dispatchers.IO) {
                if (secretCipher.isEncrypted(stored)) secretCipher.decrypt(stored) else null
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } ?: return null
        val ids = plain.split('\n')
        return ids.getOrNull(1)?.takeIf { ids.size == 2 && ids[0] == firebaseUid && it.isNotBlank() }
    }

    companion object {
        private val KEY_ACCOUNT_BINDING = stringPreferencesKey("encrypted_account_binding")
        internal val KEY_ENCRYPTED_SESSION = stringPreferencesKey("encrypted_user_session")
        private const val TAG = "SupabaseSessionManager"
    }
}
