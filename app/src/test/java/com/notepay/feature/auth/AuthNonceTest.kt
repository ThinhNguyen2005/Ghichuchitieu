package com.notepay.feature.auth

import androidx.credentials.Credential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.NoCredentialException
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.common.truth.Truth.assertThat
import com.notepay.feature.auth.main.GoogleSignInNonceGenerator
import com.notepay.feature.auth.main.googleSheetCredentialRequest
import com.notepay.feature.auth.main.requestGoogleCredential
import com.notepay.feature.auth.main.signInWithGoogleCredentialRequest
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class AuthNonceTest {

    @Test
    fun `generateRawNonce returns two distinct samples with 32-byte url-safe base64 encoding`() {
        val first = GoogleSignInNonceGenerator.generateRawNonce()
        val second = GoogleSignInNonceGenerator.generateRawNonce()

        assertThat(first).isNotEqualTo(second)
        assertThat(first).doesNotContain("=")
        assertThat(first).doesNotContain("+")
        assertThat(first).doesNotContain("/")
        assertThat(second).doesNotContain("=")
        assertThat(second).doesNotContain("+")
        assertThat(second).doesNotContain("/")
        assertThat(Base64.getUrlDecoder().decode(first)).hasLength(32)
        assertThat(Base64.getUrlDecoder().decode(second)).hasLength(32)
    }

    @Test
    fun `sha256Hex matches standard NIST SHA-256 test vectors`() {
        assertThat(GoogleSignInNonceGenerator.sha256Hex("")).isEqualTo(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
        )
        assertThat(GoogleSignInNonceGenerator.sha256Hex("abc")).isEqualTo(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
        )
    }

    @Test
    fun `googleSheetCredentialRequest attaches hashedNonce to GetGoogleIdOption`() {
        val hashedNonce = GoogleSignInNonceGenerator.sha256Hex("sample-raw-nonce")

        val authorizedReq = googleSheetCredentialRequest(
            webClientId = "test-web-client-id",
            authorizedOnly = true,
            hashedNonce = hashedNonce,
        )
        val allAccountsReq = googleSheetCredentialRequest(
            webClientId = "test-web-client-id",
            authorizedOnly = false,
            hashedNonce = hashedNonce,
        )

        val authorizedOption = authorizedReq.credentialOptions.single() as GetGoogleIdOption
        val allAccountsOption = allAccountsReq.credentialOptions.single() as GetGoogleIdOption
        assertThat(authorizedOption.nonce).isEqualTo(hashedNonce)
        assertThat(allAccountsOption.nonce).isEqualTo(hashedNonce)
    }

    @Test
    fun `signInWithGoogleCredentialRequest and requestGoogleCredential attach hashedNonce to all flows`() = runTest {
        val hashedNonce = GoogleSignInNonceGenerator.sha256Hex("fallback-raw-nonce")
        val directButtonOption = signInWithGoogleCredentialRequest("test-web-client-id", hashedNonce)
            .credentialOptions
            .single() as GetSignInWithGoogleOption
        assertThat(directButtonOption.nonce).isEqualTo(hashedNonce)

        val requests = mutableListOf<GetCredentialRequest>()
        val expectedCredential = mockk<Credential>()

        val result = requestGoogleCredential("test-web-client-id", hashedNonce) { request ->
            requests += request
            if (requests.size < 3) throw NoCredentialException("No matching accounts")
            expectedCredential
        }

        assertThat(result).isSameInstanceAs(expectedCredential)
        assertThat(requests).hasSize(3)
        assertThat((requests[0].credentialOptions.single() as GetGoogleIdOption).nonce).isEqualTo(hashedNonce)
        assertThat((requests[1].credentialOptions.single() as GetGoogleIdOption).nonce).isEqualTo(hashedNonce)
        assertThat((requests[2].credentialOptions.single() as GetSignInWithGoogleOption).nonce).isEqualTo(hashedNonce)
    }
}
