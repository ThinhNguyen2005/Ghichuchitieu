package com.notepay.data.security

import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

interface SecretCipher {
    fun encrypt(plainText: String): String
    fun decrypt(storedValue: String): String?
    fun isEncrypted(storedValue: String): Boolean
}

/** Strict binary envelope; unlike legacy text decrypt, never accepts plaintext. */
interface BinarySecretCipher {
    fun seal(plainBytes: ByteArray, associatedData: ByteArray): ByteArray
    fun open(packet: ByteArray, associatedData: ByteArray): ByteArray?
}

internal class AesGcmSecretCipher(private val keyProvider: (create: Boolean) -> SecretKey) : SecretCipher, BinarySecretCipher {
    override fun encrypt(plainText: String): String {
        val packet = seal(plainText.toByteArray(Charsets.UTF_8), ByteArray(0))
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(packet)
    }

    override fun decrypt(storedValue: String): String? {
        if (!storedValue.startsWith(ENCRYPTED_MARKER)) return storedValue
        if (!isEncrypted(storedValue)) return null
        return try {
            val packet = Base64.getUrlDecoder().decode(storedValue.removePrefix(PREFIX))
            open(packet, ByteArray(0))?.let { String(it, Charsets.UTF_8) }
        } catch (_: Exception) {
            null
        }
    }

    override fun isEncrypted(storedValue: String): Boolean = storedValue.startsWith(PREFIX)

    override fun seal(plainBytes: ByteArray, associatedData: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keyProvider(true))
        check(cipher.iv.size == IV_SIZE)
        if (associatedData.isNotEmpty()) cipher.updateAAD(associatedData)
        return cipher.iv + cipher.doFinal(plainBytes)
    }

    override fun open(packet: ByteArray, associatedData: ByteArray): ByteArray? {
        if (packet.size < IV_SIZE + TAG_BITS / Byte.SIZE_BITS) return null
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, keyProvider(false), GCMParameterSpec(TAG_BITS, packet.copyOfRange(0, IV_SIZE)))
            if (associatedData.isNotEmpty()) cipher.updateAAD(associatedData)
            // Authentication is verified by doFinal before any plaintext is returned.
            cipher.doFinal(packet, IV_SIZE, packet.size - IV_SIZE)
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val TAG_BITS = 128
        const val IV_SIZE = 12
        const val PREFIX = "enc:v1:"
        const val ENCRYPTED_MARKER = "enc:"
    }
}

@Singleton
class AndroidKeystoreSecretCipher @Inject constructor() : SecretCipher, BinarySecretCipher {
    private val cipher = AesGcmSecretCipher { create -> if (create) getOrCreateKey() else getExistingKey() }

    override fun encrypt(plainText: String): String = cipher.encrypt(plainText)

    override fun decrypt(storedValue: String): String? = cipher.decrypt(storedValue)

    override fun isEncrypted(storedValue: String): Boolean = cipher.isEncrypted(storedValue)

    override fun seal(plainBytes: ByteArray, associatedData: ByteArray): ByteArray = cipher.seal(plainBytes, associatedData)

    override fun open(packet: ByteArray, associatedData: ByteArray): ByteArray? = cipher.open(packet, associatedData)

    private fun getExistingKey(): SecretKey = (keyStore().getKey(KEY_ALIAS, null) as? SecretKey)
        ?: throw GeneralSecurityException("Secret key unavailable")

    private fun getOrCreateKey(): SecretKey = synchronized(KEY_LOCK) {
        val store = keyStore()
        (store.getKey(KEY_ALIAS, null) as? SecretKey) ?: KeyGenerator.getInstance(KEY_ALGORITHM, KEYSTORE_PROVIDER).apply {
            init(android.security.keystore.KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT,
            ).setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_SIZE_BITS)
                .setRandomizedEncryptionRequired(true)
                .build())
        }.generateKey()
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }

    private companion object {
        const val KEY_ALIAS = "notepay_secrets_aes_v1"
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val KEY_ALGORITHM = "AES"
        const val KEY_SIZE_BITS = 256
        val KEY_LOCK = Any()
    }
}
