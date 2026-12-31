package com.notepay.data.backup

import com.google.common.truth.Truth.assertThat
import com.notepay.data.security.AesGcmSecretCipher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator
import kotlin.test.assertFailsWith

/** Real JVM JCA + Android AtomicFile under Robolectric. No device credential or AndroidKeyStore claim. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LegacyArchiveStoreTest {
    @get:Rule val temp = TemporaryFolder()

    private fun raw(version: Int = 2, suffix: String = ""): ByteArray =
        ("\uFEFF{\r\n  \"version\":$version, \"data\":{\"wallets\":[{\"name\":\"Ví tổng hợp $suffix\"}]," +
            "\"transactions\":[{}],\"billSplits\":[{}]}\r\n}\r\n  ").toByteArray(Charsets.UTF_8)

    @Test
    fun originalBomCrLfWhitespaceAndNonAsciiSurviveAuthenticatedArchiveReopenExactly() = runTest {
        val directory = temp.newFolder()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val cipher = AesGcmSecretCipher { key }
        val original = raw()
        val digest = BackupFileBytes.sha256(original)
        val store = LegacyArchiveStore(directory, cipher)
        val preview = BackupFileBytes.legacyPreview(original)
        assertThat(preview.version).isEqualTo(2)
        assertThat(preview.walletCount).isEqualTo(1)
        val saved = store.archive(original, digest)
        assertThat(saved.sizeBytes).isEqualTo(original.size)
        assertThat(saved.sha256).isEqualTo(digest)
        assertThat(saved.preview).isEqualTo(preview)
        val rawFile = File(directory, "${saved.id}.qbk")
        assertThat(rawFile.readBytes().contentEquals(original)).isFalse()
        assertThat(String(rawFile.readBytes(), Charsets.ISO_8859_1)).doesNotContain("wallets")
        val reopened = LegacyArchiveStore(directory, AesGcmSecretCipher { key })
        assertThat(reopened.list().archives).containsExactly(saved)
        assertThat(reopened.verifiedBytes(saved.id, digest).contentEquals(original)).isTrue()
        assertThat(reopened.archive(original, digest)).isEqualTo(saved)
        assertThat(directory.listFiles()?.count { it.name.endsWith(".qbk") }).isEqualTo(1)
        assertFailsWith<IllegalStateException> { reopened.verifiedBytes(saved.id, "bad-digest") }
    }

    @Test
    fun tamperedSwappedWrongKeyAndPlaintextStayUnreadableWithoutDeletingOriginalCiphertext() = runTest {
        val directory = temp.newFolder()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val store = LegacyArchiveStore(directory, AesGcmSecretCipher { key })
        val original = raw()
        val saved = store.archive(original, BackupFileBytes.sha256(original))
        val file = File(directory, "${saved.id}.qbk")
        val packet = file.readBytes()
        val wrongId = UUID.randomUUID().toString()
        val copied = File(directory, "$wrongId.qbk")
        copied.writeBytes(packet)
        assertThat(store.list().unreadableCount).isEqualTo(1)
        assertFailsWith<Exception> { store.verifiedBytes(wrongId, saved.sha256) }
        assertThat(copied.exists()).isTrue()
        val wrongKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        assertThat(LegacyArchiveStore(directory, AesGcmSecretCipher { wrongKey }).list().archives).isEmpty()
        file.writeBytes(packet.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() })
        assertThat(store.list().unreadableCount).isEqualTo(2)
        assertFailsWith<Exception> { store.verifiedBytes(saved.id, saved.sha256) }
        file.writeBytes(original)
        assertThat(store.list().unreadableCount).isEqualTo(2)
        assertThat(file.exists()).isTrue()
        assertThat(copied.exists()).isTrue()
    }

    @Test
    fun invalidVersionDigestAndCapacityNeverPurgesArchivedFiles() = runTest {
        val directory = temp.newFolder()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val store = LegacyArchiveStore(directory, AesGcmSecretCipher { key })
        assertFailsWith<IllegalArgumentException> { store.archive(raw(), "wrong") }
        val current = raw(version = 4)
        assertFailsWith<IllegalArgumentException> { store.archive(current, BackupFileBytes.sha256(current)) }
        assertThat(store.list().archives).isEmpty()
        val saved = (1..4).map {
            val bytes = raw(suffix = it.toString())
            store.archive(bytes, BackupFileBytes.sha256(bytes))
        }
        val fifth = raw(suffix = "five")
        assertFailsWith<IllegalArgumentException> { store.archive(fifth, BackupFileBytes.sha256(fifth)) }
        assertThat(store.list().archives).containsExactlyElementsIn(saved)
        saved.forEach { summary ->
            assertThat(BackupFileBytes.sha256(store.verifiedBytes(summary.id, summary.sha256))).isEqualTo(summary.sha256)
        }
        assertFailsWith<IllegalArgumentException> { store.verifiedBytes("../outside", "bad") }
    }

    @Test
    fun binaryAeadRejectsWrongDomainTruncationAndTextPacketWhileStringBehaviorRemains() {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val cipher = AesGcmSecretCipher { key }
        val bytes = raw()
        val aad = "notepay-legacy-backup-v1:id".toByteArray()
        val packet = cipher.seal(bytes, aad)
        assertThat(cipher.open(packet, aad)?.contentEquals(bytes)).isTrue()
        assertThat(cipher.seal(bytes, aad).contentEquals(packet)).isFalse()
        assertThat(cipher.open(packet, "different".toByteArray())).isNull()
        assertThat(cipher.open(packet.copyOf(12), aad)).isNull()
        val text = cipher.encrypt("legacy-text")
        assertThat(cipher.decrypt(text)).isEqualTo("legacy-text")
        val textPacket = java.util.Base64.getUrlDecoder().decode(text.removePrefix("enc:v1:"))
        assertThat(cipher.open(textPacket, aad)).isNull()
        assertThat(cipher.decrypt("unencrypted-legacy")).isEqualTo("unencrypted-legacy")
    }
}
