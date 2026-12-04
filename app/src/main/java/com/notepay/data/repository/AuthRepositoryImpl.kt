package com.notepay.data.repository

import android.content.Context
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import com.notepay.core.common.AppLogger
import com.notepay.data.remote.supabase.SupabaseClientProvider
import com.notepay.di.IoDispatcher
import com.notepay.domain.model.AuthUser
import com.notepay.domain.repository.AuthRepository
import com.notepay.domain.repository.AuthUnavailableException
import com.notepay.domain.repository.SupabaseBridgeStatus
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.providers.Google
import io.github.jan.supabase.auth.providers.builtin.IDToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Implementation của AuthRepository sử dụng Firebase Authentication.
 * Hỗ trợ an toàn khi Firebase chưa được cấu hình (thiếu google-services.json) mà không gây crash app.
 */
@Singleton
class AuthRepositoryImpl internal constructor(
    private val authProvider: () -> FirebaseAuth?,
    private val ioDispatcher: CoroutineDispatcher,
    private val supabaseClientProvider: SupabaseClientProvider? = null,
) : AuthRepository {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        supabaseClientProvider: SupabaseClientProvider,
    ) : this(
        authProvider = {
            try {
                if (FirebaseApp.getApps(context).isNotEmpty()) {
                    FirebaseAuth.getInstance()
                } else {
                    null
                }
            } catch (_: Exception) {
                null
            }
        },
        ioDispatcher = ioDispatcher,
        supabaseClientProvider = supabaseClientProvider,
    )

    override fun observeAuthState(): Flow<AuthUser?> = callbackFlow {
        val auth = authProvider()
        if (auth == null) {
            trySend(null)
            awaitClose { }
            return@callbackFlow
        }

        // Phát ra trạng thái ban đầu
        val initialUser = auth.currentUser?.toDomainModel()
        trySend(initialUser)

        val listener = FirebaseAuth.AuthStateListener { currentAuth ->
            trySend(currentAuth.currentUser?.toDomainModel())
        }

        auth.addAuthStateListener(listener)
        awaitClose {
            auth.removeAuthStateListener(listener)
        }
    }.flowOn(ioDispatcher)

    private val _supabaseBridgeStatus = MutableStateFlow(SupabaseBridgeStatus.IDLE)
    override val supabaseBridgeStatus: StateFlow<SupabaseBridgeStatus> = _supabaseBridgeStatus.asStateFlow()

    override val currentUser: AuthUser?
        get() = authProvider()?.currentUser?.toDomainModel()

    override suspend fun signInWithGoogle(idToken: String, rawNonce: String?): Result<AuthUser> =
        withContext(ioDispatcher) {
            runCatching {
                val auth = authProvider()
                    ?: throw AuthUnavailableException()
                // Tham số thứ hai là OAuth access token, KHÔNG phải raw nonce.
                val credential = GoogleAuthProvider.getCredential(idToken, null)
                val authResult = auth.signInWithCredential(credential).await()
                val user = authResult.user
                    ?: throw IllegalStateException("Không tìm thấy thông tin người dùng sau khi xác thực.")
                bridgeSignInToSupabaseSafely(idToken, rawNonce)
                user.toDomainModel()
            }.onFailure { if (it is CancellationException) throw it }
        }

    override suspend fun signOut(): Result<Unit> = withContext(ioDispatcher) {
        runCatching {
            val auth = authProvider() ?: throw AuthUnavailableException()
            auth.signOut()
            bridgeSignOutFromSupabaseSafely()
            _supabaseBridgeStatus.value = SupabaseBridgeStatus.IDLE
            Unit
        }.onFailure { if (it is CancellationException) throw it }
    }

    private suspend fun bridgeSignInToSupabaseSafely(idToken: String, rawNonce: String?) {
        val supabaseClient = supabaseClientProvider?.client ?: return
        try {
            supabaseClient.auth.signInWith(IDToken) {
                provider = Google
                this.idToken = idToken
                if (!rawNonce.isNullOrBlank()) {
                    this.nonce = rawNonce
                }
            }
            _supabaseBridgeStatus.value = SupabaseBridgeStatus.CONNECTED
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            _supabaseBridgeStatus.value = SupabaseBridgeStatus.FAILED
            AppLogger.w(TAG, "Supabase auth bridge failed: ${error::class.simpleName}")
        }
    }

    private suspend fun bridgeSignOutFromSupabaseSafely() {
        val supabaseClient = supabaseClientProvider?.client ?: return
        try {
            supabaseClient.auth.signOut()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // Safe no-op when Supabase session cannot be cleared remotely.
        }
    }

    private fun com.google.firebase.auth.FirebaseUser.toDomainModel(): AuthUser {
        return AuthUser(
            uid = uid,
            email = email,
            displayName = displayName,
            photoUrl = photoUrl?.toString()
        )
    }

    private companion object {
        const val TAG = "AuthRepository"
    }
}
