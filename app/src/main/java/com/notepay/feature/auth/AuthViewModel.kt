package com.notepay.feature.auth.main

import android.content.Context
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.Credential
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.auth.FirebaseAuthInvalidCredentialsException
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.notepay.BuildConfig
import com.notepay.R
import com.notepay.core.common.AppLogger
import com.notepay.core.common.DiagnosticEvent
import com.notepay.domain.repository.AuthRepository
import com.notepay.domain.repository.AuthUnavailableException
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.FeedbackDuration
import com.notepay.core.designsystem.feedback.UiFeedback
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.inject.Inject

@HiltViewModel
class AuthViewModel @Inject constructor(
    private val authRepository: AuthRepository,
    @param:ApplicationContext private val appContext: Context,
) : ViewModel() {

    private val _uiState = MutableStateFlow(AuthUiState())
    val uiState: StateFlow<AuthUiState> = _uiState.asStateFlow()

    private val _feedback = MutableSharedFlow<UiFeedback>(extraBufferCapacity = 1)
    val feedback: SharedFlow<UiFeedback> = _feedback.asSharedFlow()

    init {
        viewModelScope.launch {
            authRepository.observeAuthState().collect { user ->
                _uiState.update { it.copy(user = user) }
            }
        }
    }

    /** Mở bottom sheet chọn tài khoản Google do Credential Manager cung cấp. */
    fun signInWithGoogle(
        activityContext: Context,
        overrideClientId: String? = null,
    ) {
        if (_uiState.value.isLoading) return

        val webClientId = overrideClientId ?: BuildConfig.WEB_CLIENT_ID
        if (webClientId.isBlank()) {
            _feedback.tryEmit(
                UiFeedback(
                    message = appContext.getString(R.string.auth_error_missing_client_id),
                    type = FeedbackType.Error,
                    duration = FeedbackDuration.Long
                )
            )
            return
        }

        _uiState.update { it.copy(isLoading = true) }

        viewModelScope.launch {
            try {
                val rawNonce = GoogleSignInNonceGenerator.generateRawNonce()
                val hashedNonce = GoogleSignInNonceGenerator.sha256Hex(rawNonce)
                val credentialManager = CredentialManager.create(activityContext)
                val credential = requestGoogleCredential(webClientId, hashedNonce) { request ->
                    credentialManager.getCredential(request = request, context = activityContext).credential
                }
                if (credential is CustomCredential &&
                    credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
                ) {
                    val googleIdTokenCredential = GoogleIdTokenCredential.createFrom(credential.data)
                    val idToken = googleIdTokenCredential.idToken

                    val user = authRepository.signInWithGoogle(idToken, rawNonce).getOrThrow()
                    _uiState.update { it.copy(user = user) }
                } else {
                    emitError(appContext.getString(R.string.auth_error_unsupported_credential))
                }
            } catch (e: GetCredentialCancellationException) {
                // Google Play services có thể ánh xạ lỗi [16] thành cancellation.
                // Mã này cũng có thể xuất hiện khi OAuth/SHA hoặc quyền truy cập thử nghiệm
                // bị cấu hình sai; không thể kết luận chắc chắn tài khoản cần đăng nhập lại.
                if (e.isAccountReauthRequired()) {
                    AppLogger.record(DiagnosticEvent.AUTH_REAUTH_REQUIRED)
                    emitError(appContext.getString(R.string.auth_error_account_reauth))
                } else {
                    AppLogger.record(DiagnosticEvent.AUTH_CANCELLED)
                    _feedback.emit(
                        UiFeedback(
                            message = appContext.getString(R.string.auth_error_canceled),
                            type = FeedbackType.Info,
                            duration = FeedbackDuration.Long
                        )
                    )
                }
            } catch (_: NoCredentialException) {
                AppLogger.record(DiagnosticEvent.AUTH_NO_CREDENTIAL)
                emitError(appContext.getString(R.string.auth_error_no_credentials))
            } catch (_: GetCredentialException) {
                AppLogger.record(DiagnosticEvent.AUTH_CREDENTIAL_FAILED)
                emitError(appContext.getString(R.string.auth_error_google_services))
            } catch (e: CancellationException) {
                throw e
            } catch (_: AuthUnavailableException) {
                AppLogger.record(DiagnosticEvent.AUTH_UNAVAILABLE)
                emitError(appContext.getString(R.string.auth_error_firebase_unavailable))
            } catch (_: FirebaseAuthInvalidCredentialsException) {
                AppLogger.record(DiagnosticEvent.AUTH_CREDENTIAL_REJECTED)
                emitError(appContext.getString(R.string.auth_error_invalid_credentials))
            } catch (_: FirebaseNetworkException) {
                AppLogger.record(DiagnosticEvent.AUTH_NETWORK_FAILED)
                emitError(appContext.getString(R.string.auth_error_network))
            } catch (_: IOException) {
                AppLogger.record(DiagnosticEvent.AUTH_NETWORK_FAILED)
                emitError(appContext.getString(R.string.auth_error_network))
            } catch (_: Exception) {
                AppLogger.record(DiagnosticEvent.AUTH_SIGN_IN_FAILED)
                emitError(appContext.getString(R.string.auth_error_generic))
            } finally {
                _uiState.update { it.copy(isLoading = false) }
            }
        }
    }

    /**
     * Đăng xuất khỏi Firebase Auth và xóa trạng thái lưu phiên Credential Manager trên máy.
     */
    fun signOut(context: Context) {
        if (_uiState.value.isSigningOut) return

        _uiState.update { it.copy(isSigningOut = true) }

        viewModelScope.launch {
            try {
                authRepository.signOut().getOrThrow()
                _uiState.update { it.copy(user = null) }
                // Xóa trạng thái lựa chọn tài khoản để lần sau người dùng có thể chọn tài khoản khác
                try {
                    val credentialManager = CredentialManager.create(context)
                    credentialManager.clearCredentialState(ClearCredentialStateRequest())
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    AppLogger.record(DiagnosticEvent.AUTH_CREDENTIAL_CLEAR_FAILED)
                    _feedback.emit(
                        UiFeedback(
                            message = appContext.getString(R.string.auth_error_clear_credential),
                            type = FeedbackType.Info,
                            duration = FeedbackDuration.Long
                        )
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                AppLogger.record(DiagnosticEvent.AUTH_SIGN_OUT_FAILED)
                emitError(appContext.getString(R.string.auth_error_sign_out_failed))
            } finally {
                _uiState.update { it.copy(isSigningOut = false) }
            }
        }
    }

    private suspend fun emitError(message: String) {
        _feedback.emit(
            UiFeedback(message = message, type = FeedbackType.Error, duration = FeedbackDuration.Long)
        )
    }
}

internal object GoogleSignInNonceGenerator {
    private const val NONCE_BYTE_COUNT = 32
    private const val HEX_CHARS = "0123456789abcdef"
    private val secureRandom = SecureRandom()

    fun generateRawNonce(): String {
        val bytes = ByteArray(NONCE_BYTE_COUNT)
        secureRandom.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun sha256Hex(rawNonce: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(rawNonce.toByteArray(Charsets.UTF_8))
        return buildString(digest.size * 2) {
            for (byte in digest) {
                val unsigned = byte.toInt() and 0xFF
                append(HEX_CHARS[unsigned ushr 4])
                append(HEX_CHARS[unsigned and 0x0F])
            }
        }
    }
}

/** Prefer the Google account sheet, then use the explicit button flow if it is unavailable. */
internal suspend fun requestGoogleCredential(
    webClientId: String,
    hashedNonce: String? = null,
    getCredential: suspend (GetCredentialRequest) -> Credential,
): Credential {
    try {
        return getCredential(
            googleSheetCredentialRequest(webClientId, authorizedOnly = true, hashedNonce = hashedNonce),
        )
    } catch (_: NoCredentialException) {
        AppLogger.record(DiagnosticEvent.AUTH_TRY_ALL_ACCOUNTS)
    }

    try {
        return getCredential(
            googleSheetCredentialRequest(webClientId, authorizedOnly = false, hashedNonce = hashedNonce),
        )
    } catch (_: NoCredentialException) {
        // Google documents that disabled Sign-in prompts can suppress the bottom sheet.
        AppLogger.record(DiagnosticEvent.AUTH_TRY_EXPLICIT_SIGN_IN)
    }

    return getCredential(signInWithGoogleCredentialRequest(webClientId, hashedNonce = hashedNonce))
}

/** Yêu cầu Google ID Token qua bottom sheet; có thể lọc tài khoản đã cấp quyền. */
internal fun googleSheetCredentialRequest(
    webClientId: String,
    authorizedOnly: Boolean,
    hashedNonce: String? = null,
): GetCredentialRequest =
    GetCredentialRequest.Builder()
        .addCredentialOption(
            GetGoogleIdOption.Builder()
                .setServerClientId(webClientId)
                .setFilterByAuthorizedAccounts(authorizedOnly)
                .setAutoSelectEnabled(false)
                .apply {
                    if (!hashedNonce.isNullOrBlank()) {
                        setNonce(hashedNonce)
                    }
                }
                .build()
        )
        .build()

/** Yêu cầu Google ID Token qua nút đăng nhập tường minh khi bottom sheet không khả dụng. */
internal fun signInWithGoogleCredentialRequest(
    webClientId: String,
    hashedNonce: String? = null,
): GetCredentialRequest =
    GetCredentialRequest.Builder()
        .addCredentialOption(
            GetSignInWithGoogleOption.Builder(webClientId)
                .apply {
                    if (!hashedNonce.isNullOrBlank()) {
                        setNonce(hashedNonce)
                    }
                }
                .build()
        )
        .build()

/**
 * Google Play Services nhét mã lỗi nội bộ vào message, ví dụ "[16] Account reauth failed.",
 * và Credential Manager ánh xạ nó thành [GetCredentialCancellationException] giống hệt khi
 * người dùng bấm huỷ. Đây là lỗi từ Google Play services và có thể liên quan OAuth,
 * không nhất thiết là phiên tài khoản hết hạn.
 */
internal fun GetCredentialException.isAccountReauthRequired(): Boolean {
    val message = message.orEmpty()
    return message.startsWith("[16]") || message.contains("reauth", ignoreCase = true)
}
