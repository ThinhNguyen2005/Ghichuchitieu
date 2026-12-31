package com.notepay.data.backup

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import com.notepay.data.security.BinarySecretCipher
import com.notepay.di.IoDispatcher
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** Always UNKNOWN provenance. This is an archive reference, never a ledger entity. */
data class LegacyArchiveSummary(
    val id: String,
    val sha256: String,
    val sizeBytes: Int,
    val preview: RestoreOutcome.LegacyPreview,
)

data class LegacyArchiveListing(val archives: List<LegacyArchiveSummary>, val unreadableCount: Int)

enum class LegacyOriginalExportResult { VERIFIED, WRITTEN_NOT_VERIFIED }

/**
 * Private encrypted original-byte quarantine. Not a database, not a cloud cache,
 * no app backup, no owner inference, no financial projection, no automatic deletion.
 * Only an explicitly device-authorized review controller may call this vault.
 */
@Singleton
class LegacyBackupVault @Inject constructor(
    @param:ApplicationContext private val context: Context,
    cipher: BinarySecretCipher,
    @param:IoDispatcher private val dispatcher: CoroutineDispatcher,
) {
    private val store = LegacyArchiveStore(File(context.noBackupFilesDir, "legacy_backup_quarantine"), cipher)

    internal suspend fun archive(bytes: ByteArray, expectedDigest: String): LegacyArchiveSummary =
        withContext(dispatcher) { store.archive(bytes, expectedDigest) }

    internal suspend fun list(): LegacyArchiveListing = withContext(dispatcher) { store.list() }

    internal suspend fun exportOriginal(
        id: String,
        expectedDigest: String,
        destination: Uri,
    ): LegacyOriginalExportResult = withContext(dispatcher) {
        val bytes = store.verifiedBytes(id, expectedDigest)
        try {
            // URI comes from an explicit CreateDocument selection, not an automatic path.
            val output = context.contentResolver.openOutputStream(destination, "wt")
                ?: throw IOException("Original file could not be written")
            output.use { it.write(bytes) }
            val readBack = try {
                context.contentResolver.openInputStream(destination)?.use { BackupFileBytes.readBounded(it) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: IOException) {
                null
            } catch (_: SecurityException) {
                null
            }
            if (readBack == null) {
                LegacyOriginalExportResult.WRITTEN_NOT_VERIFIED
            } else {
                try {
                    check(readBack.contentEquals(bytes)) { "Original export verification failed" }
                    LegacyOriginalExportResult.VERIFIED
                } finally {
                    readBack.fill(0)
                }
            }
        } finally {
            bytes.fill(0)
        }
    }
}

/** AtomicFile serializes a single opaque ciphertext; Android already provides fsync/rename. */
internal class LegacyArchiveStore(
    private val directory: File,
    private val cipher: BinarySecretCipher,
) {
    private val mutex = Mutex()

    suspend fun archive(bytes: ByteArray, expectedDigest: String): LegacyArchiveSummary = mutex.withLock {
        val digest = BackupFileBytes.sha256(bytes)
        require(digest == expectedDigest)
        val preview = BackupFileBytes.legacyPreview(bytes)
        val existing = listLocked()
        existing.archives.firstOrNull { it.sha256 == digest && it.sizeBytes == bytes.size }?.let {
            val verified = readLocked(it.id)
            try {
                check(verified.contentEquals(bytes)) { "Archive digest collision" }
                return@withLock it
            } finally {
                verified.fill(0)
            }
        }
        check(directory.isDirectory || directory.mkdirs()) { "Quarantine unavailable" }
        // Include interrupted writes in limits; never auto-remove someone else's archive.
        val candidates = candidateIds()
        val fileBytes = directory.listFiles()?.sumOf { it.length() } ?: error("Quarantine unavailable")
        require(candidates.size < MAX_ARCHIVES && fileBytes + bytes.size + MAX_CIPHER_OVERHEAD <= MAX_TOTAL_BYTES) {
            "Quarantine storage limit reached"
        }
        val id = UUID.randomUUID().toString()
        val atomic = file(id)
        check(!atomic.baseFile.exists())
        val ciphertext = cipher.seal(bytes, aad(id))
        try {
            require(ciphertext.size <= BackupFileBytes.MAX_BYTES + MAX_CIPHER_OVERHEAD)
            val stream = atomic.startWrite()
            try {
                stream.write(ciphertext)
                atomic.finishWrite(stream)
            } catch (error: Throwable) {
                atomic.failWrite(stream)
                throw error
            }
        } finally {
            ciphertext.fill(0)
        }
        // Do not report success until original bytes survive authenticated reread.
        val committed = readLocked(id)
        try {
            check(committed.contentEquals(bytes)) { "Quarantine verification failed" }
        } finally {
            committed.fill(0)
        }
        LegacyArchiveSummary(id, digest, bytes.size, preview)
    }

    suspend fun list(): LegacyArchiveListing = mutex.withLock { listLocked() }

    suspend fun verifiedBytes(id: String, digest: String): ByteArray = mutex.withLock {
        val bytes = readLocked(id)
        if (BackupFileBytes.sha256(bytes) != digest) {
            bytes.fill(0)
            error("Quarantine digest mismatch")
        }
        bytes
    }

    private fun listLocked(): LegacyArchiveListing {
        val entries = mutableListOf<LegacyArchiveSummary>()
        var unreadable = 0
        for (id in candidateIds()) {
            try {
                val bytes = readLocked(id)
                try {
                    entries += LegacyArchiveSummary(
                        id, BackupFileBytes.sha256(bytes), bytes.size, BackupFileBytes.legacyPreview(bytes),
                    )
                } finally {
                    bytes.fill(0)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Preserve the encrypted file. Never silently purge damaged entries.
                unreadable++
            }
        }
        return LegacyArchiveListing(entries, unreadable)
    }

    private fun candidateIds(): Set<String> {
        if (!directory.exists()) return emptySet()
        return checkNotNull(directory.listFiles()).mapNotNull { item ->
            val baseName = item.name.removeSuffix(".bak").removeSuffix(".new")
            if (!baseName.endsWith(".qbk")) return@mapNotNull null
            baseName.removeSuffix(".qbk").takeIf { validId(it) }
        }.toSet()
    }

    private fun readLocked(id: String): ByteArray {
        val packet = file(id).openRead().use {
            BackupFileBytes.readBounded(it, BackupFileBytes.MAX_BYTES + MAX_CIPHER_OVERHEAD)
        }
        val bytes = try {
            cipher.open(packet, aad(id)) ?: throw IOException("Quarantine authentication failed")
        } finally {
            packet.fill(0)
        }
        if (bytes.size > BackupFileBytes.MAX_BYTES) {
            bytes.fill(0)
            error("Quarantine size limit exceeded")
        }
        return bytes
    }

    private fun file(id: String): AtomicFile {
        require(validId(id))
        return AtomicFile(File(directory, "$id.qbk"))
    }

    private fun aad(id: String): ByteArray = "notepay-legacy-backup-v1:$id".toByteArray(Charsets.UTF_8)

    private fun validId(id: String): Boolean =
        runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)

    private companion object {
        const val MAX_ARCHIVES = 4
        const val MAX_CIPHER_OVERHEAD = 64
        const val MAX_TOTAL_BYTES = 80L * 1024L * 1024L + MAX_ARCHIVES * MAX_CIPHER_OVERHEAD
    }
}
