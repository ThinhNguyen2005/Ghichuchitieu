package com.notepay.data.security

import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

internal class JvmAesGcmSecretCipher(secretKey: SecretKey = generateKey()) : SecretCipher by AesGcmSecretCipher({ secretKey }) {
    private companion object {
        fun generateKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    }
}
