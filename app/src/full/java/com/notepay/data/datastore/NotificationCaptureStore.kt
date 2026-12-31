package com.notepay.data.datastore

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.notepay.domain.model.TransactionNotePolicy
import com.notepay.domain.model.TransactionType
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

enum class LearnedCaptureDecision {
    NONE,
    APPROVED,
    REJECTED,
}

object LearnedCapturePolicy {
    fun decide(approved: Int, rejected: Int): LearnedCaptureDecision = when {
        approved >= 2 && rejected == 0 -> LearnedCaptureDecision.APPROVED
        rejected >= approved && rejected > 0 -> LearnedCaptureDecision.REJECTED
        else -> LearnedCaptureDecision.NONE
    }
}

data class PendingBankNotification(
    val id: String,
    val fingerprint: String,
    val dedupeKey: String,
    val amountCents: Long,
    val type: TransactionType,
    val note: String,
    val walletId: Long,
    val primaryPackageName: String,
    val createdAtMillis: Long,
    // Null epoch marks a preserved legacy record, never an implicitly current capture.
    val ledgerEpoch: String? = null,
    val originAccountScope: String? = null,
)

private val Context.notificationCaptureDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "bank_notification_capture",
)

@Singleton
class NotificationCaptureStore internal constructor(
    private val dataStore: DataStore<Preferences>,
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
    ) : this(context.applicationContext.notificationCaptureDataStore, { System.currentTimeMillis() })

    private val pendingDecisionMutex = Mutex()
    private val dedupeMutex = Mutex()

    suspend fun tryReserveDedupeKey(dedupeKey: String): Boolean = dedupeMutex.withLock {
        if (dedupeKey.isBlank()) return@withLock false
        val now = nowMillis()
        var reserved = false
        dataStore.edit { preferences ->
            val active = preferences[DEDUPE_KEY].orEmpty()
                .mapNotNull(::decodeDedupe)
                .filter { now - it.processedAtEpochMs < DEDUPE_TTL_MILLIS }
            val nextEntries = if (active.any { it.dedupeKey == dedupeKey }) {
                active
            } else {
                reserved = true
                active + DedupeEntry(dedupeKey = dedupeKey, processedAtEpochMs = now)
            }
            val capped = nextEntries
                .sortedByDescending { it.processedAtEpochMs }
                .take(MAX_DEDUPE_ENTRIES)
            preferences[DEDUPE_KEY] = capped.map(::encodeDedupe).toSet()
        }
        reserved
    }

    suspend fun savePending(pending: PendingBankNotification): Boolean {
        val safePending = pending.copy(note = sanitizeNote(pending.note))
        val now = nowMillis()
        var inserted = false
        dataStore.edit { preferences ->
            val current = preferences[PENDING_KEY].orEmpty().mapNotNull(::decodeStoredPending)
            val active = prunePending(current, now)
            val nextEntries = if (active.none { it.pending.dedupeKey == safePending.dedupeKey }) {
                inserted = true
                prunePending(active + StoredPending(safePending, storedAtMillis = now), now)
            } else {
                active
            }
            preferences[PENDING_KEY] = nextEntries.map(::encodeStoredPending).toSet()
        }
        return inserted
    }

    suspend fun pendingForOrigin(epoch: String, accountScope: String?): List<PendingBankNotification> =
        pendingDecisionMutex.withLock {
            val now=nowMillis()
            val active=prunePending(dataStore.data.first()[PENDING_KEY].orEmpty().mapNotNull(::decodeStoredPending),now)
            active.map { it.pending }.filter { it.ledgerEpoch==epoch && it.originAccountScope==accountScope }
        }

    suspend fun processPendingDecision(
        id: String,
        stillCurrent: () -> Boolean = { true },
        process: suspend (PendingBankNotification) -> Boolean?,
    ): PendingDecisionResult? = pendingDecisionMutex.withLock {
        val now = nowMillis()
        val decoded = dataStore.data.first()[PENDING_KEY].orEmpty().mapNotNull(::decodeStoredPending)
        val active = prunePending(decoded, now)
        if (active.size != decoded.size) {
            dataStore.edit { preferences ->
                val latest = preferences[PENDING_KEY].orEmpty().mapNotNull(::decodeStoredPending)
                preferences[PENDING_KEY] = prunePending(latest, now).map(::encodeStoredPending).toSet()
            }
        }
        val pending = active.firstOrNull { it.pending.id == id }?.pending
            ?: return@withLock null
        if (pending.ledgerEpoch.isNullOrBlank() || !stillCurrent()) return@withLock PendingDecisionResult(pending, null)
        val approved = process(pending) ?: return@withLock PendingDecisionResult(pending, null)
        if (!stillCurrent()) return@withLock PendingDecisionResult(pending, null)
        val updatedAt = nowMillis()
        var finalized = false
        dataStore.edit { preferences ->
            if (!stillCurrent()) return@edit
            finalized = true
            val current = preferences[PENDING_KEY].orEmpty().mapNotNull(::decodeStoredPending)
            val remaining = prunePending(current.filterNot { it.pending.id == id }, updatedAt)
            preferences[PENDING_KEY] = remaining.map(::encodeStoredPending).toSet()

            val learning = preferences[LEARNING_KEY].orEmpty().mapNotNull(::decodeLearning).toMutableList()
            val index = learning.indexOfFirst { it.fingerprint == pending.fingerprint }
            val old = if (index >= 0) learning[index] else LearningStats(pending.fingerprint, 0, 0, updatedAt)
            val updated = if (approved) {
                old.copy(approved = old.approved + 1, updatedAtMillis = updatedAt)
            } else {
                old.copy(rejected = old.rejected + 1, updatedAtMillis = updatedAt)
            }
            if (index >= 0) learning[index] = updated else learning += updated
            val cappedLearning = learning
                .sortedByDescending { it.updatedAtMillis }
                .take(MAX_LEARNING_ENTRIES)
            preferences[LEARNING_KEY] = cappedLearning.map(::encodeLearning).toSet()
        }
        PendingDecisionResult(pending, approved.takeIf { finalized })
    }

    suspend fun learnedDecision(fingerprint: String): LearnedCaptureDecision {
        val stats = dataStore.data.first()[LEARNING_KEY].orEmpty()
            .mapNotNull(::decodeLearning)
            .firstOrNull { it.fingerprint == fingerprint }
            ?: return LearnedCaptureDecision.NONE
        return LearnedCapturePolicy.decide(stats.approved, stats.rejected)
    }

    companion object {
        internal val PENDING_KEY = stringSetPreferencesKey("pending_bank_notifications")
        internal val LEARNING_KEY = stringSetPreferencesKey("bank_notification_learning")
        internal val DEDUPE_KEY = stringSetPreferencesKey("bank_notification_dedupe")
        internal const val DEDUPE_TTL_MILLIS = 24L * 60L * 60L * 1_000L
        internal const val MAX_DEDUPE_ENTRIES = 200
        internal const val PENDING_TTL_MILLIS = 7L * 24L * 60L * 60L * 1_000L
        internal const val MAX_PENDING_ENTRIES = 100
        internal const val MAX_LEARNING_ENTRIES = 100
        private const val SEPARATOR = "|"

        fun sanitizeNote(note: String): String = TransactionNotePolicy.truncate(
            note
                .replace(
                    Regex("(?i)\\b(?:tktt|tk|tài khoản|tai khoan)\\s*[:#|]?\\s*[a-z0-9*x-]{4,}"),
                    "tài khoản: [đã ẩn]",
                )
                .replace(Regex("(?i)\\b[a-z*x]{2,}\\d{4,}\\b"), "[đã ẩn]")
                .replace(Regex("\\b\\d{6,}\\b"), "[đã ẩn]")
        )

        private data class StoredPending(
            val pending: PendingBankNotification,
            val storedAtMillis: Long,
        )

        private data class DedupeEntry(
            val dedupeKey: String,
            val processedAtEpochMs: Long,
        )

        private fun prunePending(entries: List<StoredPending>, now: Long): List<StoredPending> =
            entries
                .filter { now - it.storedAtMillis < PENDING_TTL_MILLIS }
                .sortedWith(
                    compareByDescending<StoredPending> { it.storedAtMillis }
                        .thenByDescending { it.pending.createdAtMillis },
                )
                .take(MAX_PENDING_ENTRIES)

        private fun encodeDedupe(value: DedupeEntry): String =
            listOf(encodeText(value.dedupeKey), value.processedAtEpochMs.toString()).joinToString(SEPARATOR)

        private fun decodeDedupe(value: String): DedupeEntry? = runCatching {
            val fields = value.split(SEPARATOR)
            if (fields.size != 2) return null
            DedupeEntry(
                dedupeKey = decodeText(fields[0]),
                processedAtEpochMs = fields[1].toLong(),
            )
        }.getOrNull()

        private fun encodeStoredPending(value: StoredPending): String = listOf(
            value.pending.id,
            value.pending.fingerprint,
            value.pending.dedupeKey,
            value.pending.amountCents.toString(),
            value.pending.type.name,
            encodeText(value.pending.note),
            value.pending.walletId.toString(),
            value.pending.primaryPackageName,
            value.pending.createdAtMillis.toString(),
            value.storedAtMillis.toString(),
            encodeText(value.pending.ledgerEpoch.orEmpty()),
            encodeText(value.pending.originAccountScope.orEmpty()),
        ).joinToString(SEPARATOR)

        private fun decodeStoredPending(value: String): StoredPending? = runCatching {
            val fields = value.split(SEPARATOR)
            if (fields.size !in setOf(9, 10, 12)) return null
            val createdAtMillis = fields[8].toLong()
            val storedAtMillis = if (fields.size >= 10) fields[9].toLong() else createdAtMillis
            val pending = PendingBankNotification(
                id = fields[0],
                fingerprint = fields[1],
                dedupeKey = fields[2],
                amountCents = fields[3].toLong(),
                type = TransactionType.valueOf(fields[4]),
                note = decodeText(fields[5]),
                walletId = fields[6].toLong(),
                primaryPackageName = fields[7],
                createdAtMillis = createdAtMillis,
                ledgerEpoch = if (fields.size == 12) decodeText(fields[10]).ifBlank { null } else null,
                originAccountScope = if (fields.size == 12) decodeText(fields[11]).ifBlank { null } else null,
            )
            StoredPending(pending = pending, storedAtMillis = storedAtMillis)
        }.getOrNull()

        private data class LearningStats(
            val fingerprint: String,
            val approved: Int,
            val rejected: Int,
            val updatedAtMillis: Long,
        )

        private fun encodeLearning(value: LearningStats): String =
            listOf(value.fingerprint, value.approved, value.rejected, value.updatedAtMillis).joinToString(SEPARATOR)

        private fun decodeLearning(value: String): LearningStats? = runCatching {
            val fields = value.split(SEPARATOR)
            if (fields.size != 3 && fields.size != 4) return null
            val updatedAtMillis = if (fields.size == 4) fields[3].toLong() else 0L
            LearningStats(fields[0], fields[1].toInt(), fields[2].toInt(), updatedAtMillis)
        }.getOrNull()

        private fun encodeText(value: String): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray())

        private fun decodeText(value: String): String =
            String(Base64.getUrlDecoder().decode(value))
    }
}

data class PendingDecisionResult(
    val pending: PendingBankNotification,
    val approved: Boolean?,
)
