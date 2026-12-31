package com.notepay.domain.repository

import com.notepay.domain.model.AuthUser
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class SupabaseBridgeStatus {
    IDLE,
    CONNECTED,
    FAILED,
}

/**
 * Hợp đồng Repository cho Authentication theo Clean Architecture.
 * Domain layer chỉ phụ thuộc vào AuthUser, độc lập hoàn toàn với Firebase và Credential Manager.
 */
interface AuthRepository {
    /**
     * Luồng phát trạng thái xác thực theo thời gian thực (realtime).
     * Phát ra null khi chưa đăng nhập, hoặc AuthUser khi đã đăng nhập thành công.
     */
    fun observeAuthState(): Flow<AuthUser?>

    /**
     * Người dùng hiện tại tại thời điểm gọi (synchronous snapshot).
     */
    val currentUser: AuthUser?

    /**
     * Trạng thái cầu nối phiên đăng nhập sang Supabase Auth.
     */
    val supabaseBridgeStatus: StateFlow<SupabaseBridgeStatus>
        get() = MutableStateFlow(SupabaseBridgeStatus.IDLE)

    /**
     * Xác thực với Firebase bằng Google ID Token và cầu nối sang Supabase Auth với rawNonce (nếu có).
     * Nonce chỉ dùng cho Google ID Token / Supabase; Firebase không nhận nonce như access token.
     */
    suspend fun signInWithGoogle(idToken: String, rawNonce: String? = null): Result<AuthUser>

    /**
     * Đăng xuất khỏi Firebase Auth.
     */
    suspend fun signOut(): Result<Unit>

    /** Retry safe data admission after an interrupted authentication transition. */
    suspend fun retryLedgerAdmission(): Boolean = false
}

/** Firebase Authentication không được cấu hình trong bản ứng dụng hiện tại. */
class AuthUnavailableException : IllegalStateException("Firebase Authentication is unavailable")
