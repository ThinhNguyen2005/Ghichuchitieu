package com.notepay.data.remote.supabase

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStoreFile
import com.google.common.truth.Truth.assertThat
import com.notepay.data.security.JvmAesGcmSecretCipher
import io.github.jan.supabase.auth.user.UserSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EncryptedSupabaseSessionManagerTest {

    private lateinit var cipher: JvmAesGcmSecretCipher
    private lateinit var rawStore: DataStore<Preferences>
    private lateinit var sessionManager: EncryptedSupabaseSessionManager

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        cipher = JvmAesGcmSecretCipher()
        rawStore = PreferenceDataStoreFactory.create(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            produceFile = { context.preferencesDataStoreFile("supabase_auth_session_${System.nanoTime()}") },
        )
        sessionManager = EncryptedSupabaseSessionManager(cipher, rawStore)
    }

    @Test
    fun `saveSession encrypts tokens at rest and loadSession restores UserSession`() = runTest {
        val accessToken = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.payload.signature"
        val refreshToken = "refresh-token-secret-value-12345"
        val session = UserSession(
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresIn = 3600L,
            tokenType = "bearer",
            expiresAt = Instant.fromEpochMilliseconds(1_800_000_000_000L),
        )

        sessionManager.saveSession(session)

        val rawStored = rawStore.data.first()[EncryptedSupabaseSessionManager.KEY_ENCRYPTED_SESSION]
        assertThat(rawStored).isNotNull()
        assertThat(rawStored).startsWith("enc:v1:")
        assertThat(rawStored).doesNotContain(accessToken)
        assertThat(rawStored).doesNotContain(refreshToken)

        val restored = sessionManager.loadSession()
        assertThat(restored).isEqualTo(session)
    }

    @Test
    fun `deleteSession clears stored session`() = runTest {
        val session = UserSession(
            accessToken = "jwt-access-token",
            refreshToken = "jwt-refresh-token",
            expiresIn = 3600L,
            tokenType = "bearer",
            expiresAt = Instant.fromEpochMilliseconds(1_800_000_000_000L),
        )

        sessionManager.saveSession(session)
        assertThat(sessionManager.loadSession()).isNotNull()

        sessionManager.deleteSession()

        assertThat(rawStore.data.first()[EncryptedSupabaseSessionManager.KEY_ENCRYPTED_SESSION]).isNull()
        assertThat(sessionManager.loadSession()).isNull()
    }

    @Test
    fun `loadSession returns null and auto-deletes corrupt ciphertext`() = runTest {
        rawStore.edit { preferences ->
            preferences[EncryptedSupabaseSessionManager.KEY_ENCRYPTED_SESSION] = "enc:v1:not-valid-base64-ciphertext!!!"
        }

        val restored = sessionManager.loadSession()

        assertThat(restored).isNull()
        assertThat(rawStore.data.first()[EncryptedSupabaseSessionManager.KEY_ENCRYPTED_SESSION]).isNull()
    }

    @Test
    fun `loadSession returns null and auto-deletes corrupt json payload`() = runTest {
        val encryptedInvalidJson = cipher.encrypt("""{"not_a_valid_session":true}""")
        rawStore.edit { preferences ->
            preferences[EncryptedSupabaseSessionManager.KEY_ENCRYPTED_SESSION] = encryptedInvalidJson
        }

        val restored = sessionManager.loadSession()

        assertThat(restored).isNull()
        assertThat(rawStore.data.first()[EncryptedSupabaseSessionManager.KEY_ENCRYPTED_SESSION]).isNull()
    }
}
