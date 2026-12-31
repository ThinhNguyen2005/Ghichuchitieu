package com.notepay.data.security

import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

internal class JvmAesGcmSecretCipher private constructor(delegate: AesGcmSecretCipher) :
    SecretCipher by delegate, BinarySecretCipher by delegate {
    constructor(secretKey: SecretKey = generateKey()) : this(AesGcmSecretCipher({ secretKey }))
    private companion object {
        fun generateKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    }
}
