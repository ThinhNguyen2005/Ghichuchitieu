package com.notepay.data.sync

import com.google.common.truth.Truth.assertThat
import com.notepay.domain.shared.SharedWalletPermissionDeniedException
import com.notepay.domain.shared.SharedWalletSessionRequiredException
import io.github.jan.supabase.exceptions.RestException
import io.mockk.every
import io.mockk.mockk
import org.junit.Test

class SharedWalletSyncErrorsTest {
    @Test
    fun normalizes401And403WithoutCopyingRawResponse() {
        val unauthorized = responseError(401)
        val forbidden = responseError(403)

        assertThat(unauthorized.message).contains(SYNTHETIC_RESPONSE_MARKER)
        assertThat(forbidden.message).contains(SYNTHETIC_RESPONSE_MARKER)

        val session = normalizeSharedWalletSyncError(unauthorized)
        val permission = normalizeSharedWalletSyncError(forbidden)

        assertThat(session).isInstanceOf(SharedWalletSessionRequiredException::class.java)
        assertThat(permission).isInstanceOf(SharedWalletPermissionDeniedException::class.java)
        assertThat(session.cause).isNull()
        assertThat(permission.cause).isNull()
        assertThat(session.message).isEqualTo("Shared wallet sign-in required")
        assertThat(permission.message).isEqualTo("Permission denied for shared wallet operation")
        assertThat(session.message).doesNotContain(SYNTHETIC_RESPONSE_MARKER)
        assertThat(permission.message).doesNotContain(SYNTHETIC_RESPONSE_MARKER)
    }

    @Test
    fun temporaryHttpFailureRemainsAvailableForBoundedRetry() {
        for (code in listOf(429, 503)) {
            val error = responseError(code)
            assertThat(normalizeSharedWalletSyncError(error)).isSameInstanceAs(error)
        }
    }

    private fun responseError(code: Int): RestException = mockk {
        every { statusCode } returns code
        every { message } returns "HTTP $code: $SYNTHETIC_RESPONSE_MARKER"
    }

    private companion object {
        const val SYNTHETIC_RESPONSE_MARKER = "synthetic-provider-body-must-not-leak"
    }
}
