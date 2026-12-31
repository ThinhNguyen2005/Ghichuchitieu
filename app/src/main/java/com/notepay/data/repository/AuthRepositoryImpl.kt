package com.notepay.data.repository

import android.content.Context
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import com.notepay.core.common.AppLogger
import com.notepay.data.remote.supabase.SupabaseClientProvider
import com.notepay.data.remote.supabase.LedgerAuthCoordinator
import com.notepay.data.local.LedgerAuthority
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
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
    private val ledgerAuth: LedgerAuthCoordinator? = null,
) : AuthRepository {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        supabaseClientProvider: SupabaseClientProvider,
        ledgerAuth: LedgerAuthCoordinator,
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
        ledgerAuth = ledgerAuth,
    )

    private val identityMutex = Mutex()

    private val processScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val sharedAuthState by lazy { callbackFlow<AuthUser?> {
        val auth = authProvider()
        if (auth == null) {
            trySend(null)
            awaitClose { }
            return@callbackFlow
        }

        // Phát ra trạng thái ban đầu
        val initialUser = auth.currentUser?.toDomainModel()
        trySend(initialUser)

        var selected = auth.currentUser?.uid
        suspend fun restoreSelection() {
            identityMutex.withLock {
                val uid = auth.currentUser?.uid
                val next = ledgerAuth?.closeAdmission() ?: return@withLock
                ledgerAuth.restoreBound(next, uid) { auth.currentUser?.uid == uid }
            }
        }
        val listener = FirebaseAuth.AuthStateListener { currentAuth ->
            val uid = currentAuth.currentUser?.uid
            if (uid != selected) {
                selected = uid
                ledgerAuth?.closeAdmission()
                launch { restoreSelection() }
            }
            trySend(currentAuth.currentUser?.toDomainModel())
        }
        val observer = launch {
            val sdk = supabaseClientProvider?.client?.auth
            if (sdk == null) restoreSelection()
            else sdk.sessionStatus.collectLatest {
                ledgerAuth?.closeAdmission()
                restoreSelection()
            }
        }

        val restoredActorObserver = launch {
            var hadVerifiedActor = false
            var attemptedLocalEpoch: String? = null
            ledgerAuth?.permit?.collect { permit ->
                if (permit?.accountScope != null) hadVerifiedActor = true
                else if (permit != null && auth.currentUser != null &&
                    shouldReverifyLocal(hadVerifiedActor, attemptedLocalEpoch, permit.epoch)
                ) {
                    // Also re-verify after cold-start restoration resumes at a new durable epoch.
                    // Record the attempt before transition so offline LOCAL fallback does not loop.
                    hadVerifiedActor = false
                    attemptedLocalEpoch = permit.epoch
                    restoreSelection()
                }
            }
        }
        auth.addAuthStateListener(listener)
        awaitClose {
            observer.cancel()
            restoredActorObserver.cancel()
            auth.removeAuthStateListener(listener)
        }
    }.flowOn(ioDispatcher).shareIn(processScope, SharingStarted.Eagerly, replay = 1) }

    override fun observeAuthState(): Flow<AuthUser?> = sharedAuthState

    private val _supabaseBridgeStatus = MutableStateFlow(SupabaseBridgeStatus.IDLE)
    override val supabaseBridgeStatus: StateFlow<SupabaseBridgeStatus> = _supabaseBridgeStatus.asStateFlow()

    override val currentUser: AuthUser?
        get() = authProvider()?.currentUser?.toDomainModel()

    override suspend fun signInWithGoogle(idToken: String, rawNonce: String?): Result<AuthUser> =
        withContext(ioDispatcher) {
            identityMutex.withLock {
                val coordinator = ledgerAuth
                // Close only once this operation owns the auth mutex. A cancelled waiter must not
                // close admission owned by the in-flight operation.
                var boundary = coordinator?.closeAdmission()
                try {
                    val auth = authProvider() ?: throw AuthUnavailableException()
                    val credential = GoogleAuthProvider.getCredential(idToken, null)
                    val user = auth.signInWithCredential(credential).await().user
                        ?: throw IllegalStateException("Không tìm thấy thông tin người dùng sau khi xác thực.")
                    check(auth.currentUser?.uid == user.uid) { "Auth selection changed" }
                    coordinator?.clearBindingAndSession()
                    _supabaseBridgeStatus.value = SupabaseBridgeStatus.IDLE
                    bridgeSignInToSupabaseSafely(idToken, rawNonce)
                    check(auth.currentUser?.uid == user.uid) { "Auth selection changed" }
                    if (coordinator != null) {
                        val next = coordinator.closeAdmission()
                        boundary = next
                        if (_supabaseBridgeStatus.value == SupabaseBridgeStatus.CONNECTED) {
                            try {
                                coordinator.bindFreshBridge(next, user.uid) { auth.currentUser?.uid == user.uid }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                coordinator.restoreBound(next, user.uid) { auth.currentUser?.uid == user.uid }
                                _supabaseBridgeStatus.value = SupabaseBridgeStatus.FAILED
                            }
                        } else {
                            coordinator.restoreBound(next, null) { auth.currentUser?.uid == user.uid }
                        }
                    }
                    Result.success(user.toDomainModel())
                } catch (cancelled: CancellationException) {
                    recoverLocalAfterAuthFailure(boundary)
                    throw cancelled
                } catch (error: Exception) {
                    recoverLocalAfterAuthFailure(boundary)
                    Result.failure(error)
                }
            }
        }

    override suspend fun signOut(): Result<Unit> = withContext(ioDispatcher) {
        identityMutex.withLock {
            val coordinator = ledgerAuth
            var boundary = coordinator?.closeAdmission()
            try {
                val auth = authProvider() ?: throw AuthUnavailableException()
                auth.signOut()
                try {
                    bridgeSignOutFromSupabaseSafely()
                } finally {
                    coordinator?.clearBindingAndSession()
                }
                _supabaseBridgeStatus.value = SupabaseBridgeStatus.IDLE
                if (coordinator != null) {
                    check(auth.currentUser == null) { "Auth selection changed" }
                    val next = coordinator.closeAdmission()
                    boundary = next
                    coordinator.restoreBound(next, null) { auth.currentUser == null }
                }
                Result.success(Unit)
            } catch (cancelled: CancellationException) {
                recoverLocalAfterAuthFailure(boundary)
                throw cancelled
            } catch (error: Exception) {
                recoverLocalAfterAuthFailure(boundary)
                Result.failure(error)
            }
        }
    }

    // Failure/cancellation only recovers personal data on the *same* boundary.
    // Never create a new boundary here: a newer auth selection or restore owns admission.
    // Re-verification happens separately; do not reuse an old failed operation's cloud bearer.
    private fun shouldReverifyLocal(hadVerifiedActor: Boolean, attemptedEpoch: String?, epoch: String): Boolean =
        hadVerifiedActor || attemptedEpoch != epoch

    private suspend fun recoverLocalAfterAuthFailure(expected: LedgerAuthority.Boundary?) {
        val coordinator = ledgerAuth ?: return
        if (expected == null) return
        withContext(NonCancellable) {
            try {
                withTimeout(LOCAL_RECOVERY_TIMEOUT_MS) {
                    val selectedUid = authProvider()?.currentUser?.uid
                    coordinator.recoverLocalIfCurrent(expected) {
                        authProvider()?.currentUser?.uid == selectedUid
                    }
                }
            } catch (_: Exception) {
                // Pending durable recovery, superseded boundary, or storage uncertainty:
                // keep closed and allow explicit retry. Never mask the original failure.
            }
        }
    }

    override suspend fun retryLedgerAdmission(): Boolean = withContext(ioDispatcher) {
        withTimeoutOrNull(EXPLICIT_RETRY_TIMEOUT_MS) {
            identityMutex.withLock {
                val coordinator = ledgerAuth ?: return@withLock false
                if (coordinator.permit.value != null) return@withLock true
                val uid = authProvider()?.currentUser?.uid
                val next = coordinator.closeAdmission()
                try {
                    coordinator.restoreBound(next, uid) { authProvider()?.currentUser?.uid == uid }
                    coordinator.permit.value != null
                } catch (cancelled: CancellationException) {
                    recoverLocalAfterAuthFailure(next)
                    throw cancelled
                } catch (_: Exception) {
                    recoverLocalAfterAuthFailure(next)
                    coordinator.permit.value != null
                }
            }
        } ?: false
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
        const val LOCAL_RECOVERY_TIMEOUT_MS = 5_000L
        const val EXPLICIT_RETRY_TIMEOUT_MS = 45_000L
    }
}
