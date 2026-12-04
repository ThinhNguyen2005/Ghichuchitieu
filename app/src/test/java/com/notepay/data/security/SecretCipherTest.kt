package com.notepay.data.security

import com.google.common.truth.Truth.assertThat
import java.util.Base64
import org.junit.Test

class SecretCipherTest {
    private val cipher = JvmAesGcmSecretCipher()

    @Test
    fun `encrypt and decrypt round trip with randomized iv`() {
        val first = cipher.encrypt("AIzaSecret")
        val second = cipher.encrypt("AIzaSecret")

        assertThat(first).startsWith("enc:v1:")
        assertThat(first).isNotEqualTo(second)
        assertThat(cipher.decrypt(first)).isEqualTo("AIzaSecret")
    }

    @Test
    fun `tampered ciphertext safely fails to decrypt`() {
        val encrypted = cipher.encrypt("AIzaSecret")
        val packet = Base64.getUrlDecoder().decode(encrypted.removePrefix("enc:v1:"))
        packet[packet.lastIndex] = (packet.last().toInt() xor 1).toByte()
        val tampered = "enc:v1:" + Base64.getUrlEncoder().withoutPadding().encodeToString(packet)

        assertThat(cipher.decrypt(tampered)).isNull()
    }

    @Test
    fun `legacy plaintext is not recognized as encrypted`() {
        assertThat(cipher.isEncrypted("AIzaLegacy")).isFalse()
        assertThat(cipher.decrypt("AIzaLegacy")).isEqualTo("AIzaLegacy")
    }

    @Test
    fun `unsupported encrypted version is not treated as legacy plaintext`() {
        assertThat(cipher.isEncrypted("enc:v2:opaque")).isFalse()
        assertThat(cipher.decrypt("enc:v2:opaque")).isNull()
    }
}
