package com.notepay.data.backup

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import com.notepay.R
import com.notepay.data.local.LedgerAuthority
import java.util.UUID
import com.notepay.core.platform.widget.WidgetUpdateHelper
import com.notepay.di.IoDispatcher
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

sealed interface RestoreUiStatus {
    data object Checking : RestoreUiStatus
    data object Ready : RestoreUiStatus
    data object Working : RestoreUiStatus
    data class Pending(val phase: RestorePhase, val journalUnavailable: Boolean = false) : RestoreUiStatus
    data class Legacy(val preview: RestoreOutcome.LegacyPreview, val sizeBytes: Int, val sha256: String) : RestoreUiStatus
    data class Quarantined(val archive: LegacyArchiveSummary) : RestoreUiStatus
    data class QuarantineLibrary(val listing: LegacyArchiveListing) : RestoreUiStatus
    data class OriginalExported(val result: LegacyOriginalExportResult) : RestoreUiStatus
    data object QuarantineFailed : RestoreUiStatus
    data class Rejected(val reason: RestoreBlockReason) : RestoreUiStatus
    data class Complete(val widgetRequestFailed: Boolean) : RestoreUiStatus
    /** Do not claim that data was untouched or permit another restore blindly. */
    data object Unknown : RestoreUiStatus
}

sealed interface LegacyVaultAction {
    data object ArchivePreview : LegacyVaultAction
    data object OpenLibrary : LegacyVaultAction
    data class ExportOriginal(val id: String, val digest: String, val destination: Uri) : LegacyVaultAction
}

data class LegacyCredentialRequest internal constructor(val nonce: String, val intent: Intent)

/** Process-owned task: switching locale/Activity or leaving the backup screen does not cancel restoration. */
@Singleton
class RestoreCoordinator @Inject constructor(
    private val importer: DataImporter,
    private val legacyVault: LegacyBackupVault,
    @param:ApplicationContext private val context: Context,
    @param:IoDispatcher private val dispatcher: CoroutineDispatcher,
    private val authority: LedgerAuthority,
) {
    private val processScope = CoroutineScope(SupervisorJob() + dispatcher)
    private val lock = Any()
    private var active: Job? = null
    private var pendingLegacyBytes: ByteArray? = null
    private data class PendingCredential(val nonce: String, val action: LegacyVaultAction, val deadline: Long)
    private var pendingCredential: PendingCredential? = null
    private val mutableState = MutableStateFlow<RestoreUiStatus>(RestoreUiStatus.Checking)
    val state = mutableState.asStateFlow()

    suspend fun refreshAfterDatabaseOpen() = withContext(dispatcher) {
        synchronized(lock) {
            if (active?.isActive == true) return@withContext
            if (mutableState.value !is RestoreUiStatus.Checking) return@withContext
        }
        refreshStatus()
    }

    fun startImport(uri: Uri, origin: LedgerAuthority.Permit) = launchAction(allowed = { it == RestoreUiStatus.Ready }) {
        val bytes = authority.withOrigin(origin) { importer.readFileBytes(uri) }
        var retained = false
        try {
            val outcome = authority.withOrigin(origin) { importer.importFromJson(BackupFileBytes.parseText(bytes)) }
            if (outcome is RestoreOutcome.LegacyPreview) {
                synchronized(lock) {
                    clearLegacyBytesLocked()
                    pendingLegacyBytes = bytes
                    retained = true
                }
            }
            outcome
        } finally {
            if (!retained) bytes.fill(0)
        }
    }

    fun retryPending() = launchAction(allowed = { it is RestoreUiStatus.Pending }) {
        importer.resumePending()
    }

    fun retryStatus() {
        synchronized(lock) {
            if (active?.isActive == true || mutableState.value != RestoreUiStatus.Unknown) return
            mutableState.value = RestoreUiStatus.Checking
            active = processScope.launch { refreshStatus() }
        }
    }

    fun dismissNotice() {
        synchronized(lock) {
            if (mutableState.value is RestoreUiStatus.Complete ||
                mutableState.value is RestoreUiStatus.Legacy ||
                mutableState.value is RestoreUiStatus.Rejected ||
                mutableState.value is RestoreUiStatus.Quarantined ||
                mutableState.value is RestoreUiStatus.QuarantineLibrary ||
                mutableState.value is RestoreUiStatus.OriginalExported ||
                mutableState.value == RestoreUiStatus.QuarantineFailed
            ) {
                clearLegacyBytesLocked()
                pendingCredential = null
                mutableState.value = RestoreUiStatus.Ready
            }
        }
    }

    private suspend fun refreshStatus() {
        mutableState.value = try {
            val (_, phase) = importer.status()
            if (phase == RestorePhase.IDLE) RestoreUiStatus.Ready else RestoreUiStatus.Pending(phase, importer.pendingJournalUnavailable())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            RestoreUiStatus.Unknown
        }
    }

    private fun launchAction(allowed: (RestoreUiStatus) -> Boolean, action: suspend () -> RestoreOutcome) {
        synchronized(lock) {
            if (active?.isActive == true || !allowed(mutableState.value)) return
            mutableState.value = RestoreUiStatus.Working
            val job = processScope.launch(start = CoroutineStart.LAZY) {
                var beforeEpoch: String? = null
                val next = try {
                    beforeEpoch = importer.status().first
                    val outcome = action()
                    when (outcome) {
                        RestoreOutcome.Complete -> {
                            // Fence has reopened. This requests a widget refresh only;
                            // no claim that a launcher has rendered it yet.
                            val failed = try {
                                WidgetUpdateHelper.notifyWidgetsDataChanged(context)
                                false
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                true
                            }
                            RestoreUiStatus.Complete(failed)
                        }
                        RestoreOutcome.NoPending -> RestoreUiStatus.Ready
                        is RestoreOutcome.Pending -> RestoreUiStatus.Pending(outcome.phase, outcome.journalUnavailable)
                        is RestoreOutcome.LegacyPreview -> synchronized(lock) {
                            val bytes = checkNotNull(pendingLegacyBytes)
                            RestoreUiStatus.Legacy(outcome, bytes.size, BackupFileBytes.sha256(bytes))
                        }
                    }
                } catch (cancelled: CancellationException) {
                    withContext(NonCancellable + dispatcher) {
                        val recovered = try {
                            val (_, phase) = importer.status()
                            if (phase == RestorePhase.IDLE) RestoreUiStatus.Unknown else RestoreUiStatus.Pending(phase, importer.pendingJournalUnavailable())
                        } catch (_: Exception) {
                            RestoreUiStatus.Unknown
                        }
                        synchronized(lock) {
                            active = null
                            mutableState.value = recovered
                        }
                    }
                    throw cancelled
                } catch (error: Exception) {
                    // Only claim rejection if reread proves the epoch did not change.
                    try {
                        val (epoch, phase) = importer.status()
                        when {
                            phase != RestorePhase.IDLE -> RestoreUiStatus.Pending(phase, importer.pendingJournalUnavailable())
                            beforeEpoch != null && epoch == beforeEpoch -> RestoreUiStatus.Rejected(
                                (error as? RestoreBlockedException)?.reason ?: RestoreBlockReason.INVALID_BACKUP,
                            )
                            else -> RestoreUiStatus.Unknown
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        RestoreUiStatus.Unknown
                    }
                }
                synchronized(lock) {
                    active = null
                    mutableState.value = next
                }
            }
            active = job
            job.start()
        }
    }
    /**
     * Explicit local-device authorization. The OS owns PIN/pattern/password UI;
     * no credentials are captured. This proves device presence, not provenance
     * or membership of any Supabase account.
     */
    @Suppress("DEPRECATION")
    fun requestLegacyCredential(action: LegacyVaultAction): LegacyCredentialRequest? = synchronized(lock) {
        if (active?.isActive == true || !validLegacyActionLocked(action)) return@synchronized null
        val manager = context.getSystemService(KeyguardManager::class.java)
        if (manager == null || !manager.isDeviceSecure) return@synchronized null
        val intent = manager.createConfirmDeviceCredentialIntent(
            context.getString(R.string.backup_legacy_credential_title),
            context.getString(R.string.backup_legacy_credential_message),
        ) ?: return@synchronized null
        val nonce = UUID.randomUUID().toString()
        pendingCredential = PendingCredential(nonce, action, SystemClock.elapsedRealtime() + CREDENTIAL_WINDOW_MS)
        LegacyCredentialRequest(nonce, intent)
    }

    /** Only called by the Activity Result callback for the outstanding system credential challenge. */
    fun finishLegacyCredential(nonce: String, resultCode: Int) {
        synchronized(lock) {
            val request = pendingCredential ?: return
            if (request.nonce != nonce) return
            pendingCredential = null // exactly one result; never persist proof
            if (resultCode != Activity.RESULT_OK || SystemClock.elapsedRealtime() > request.deadline ||
                active?.isActive == true || !validLegacyActionLocked(request.action)
            ) return
            val action = request.action
            val preview = mutableState.value as? RestoreUiStatus.Legacy
            val original = if (action == LegacyVaultAction.ArchivePreview) pendingLegacyBytes else null
            mutableState.value = RestoreUiStatus.Working
            val job = processScope.launch(start = CoroutineStart.LAZY) {
                val next = try {
                    when (action) {
                        LegacyVaultAction.ArchivePreview -> RestoreUiStatus.Quarantined(
                            legacyVault.archive(checkNotNull(original), checkNotNull(preview).sha256),
                        )
                        LegacyVaultAction.OpenLibrary -> RestoreUiStatus.QuarantineLibrary(legacyVault.list())
                        is LegacyVaultAction.ExportOriginal -> RestoreUiStatus.OriginalExported(
                            legacyVault.exportOriginal(action.id, action.digest, action.destination),
                        )
                    }
                } catch (cancelled: CancellationException) {
                    synchronized(lock) {
                        active = null
                        mutableState.value = RestoreUiStatus.QuarantineFailed
                    }
                    throw cancelled
                } catch (_: Exception) {
                    RestoreUiStatus.QuarantineFailed
                } finally {
                    // The original SAF source has never been modified/deleted.
                    if (original != null) synchronized(lock) { clearLegacyBytesLocked() }
                }
                synchronized(lock) {
                    active = null
                    mutableState.value = next
                }
            }
            active = job
            job.start()
        }
    }

    private fun validLegacyActionLocked(action: LegacyVaultAction): Boolean = when (action) {
        LegacyVaultAction.ArchivePreview ->
            mutableState.value is RestoreUiStatus.Legacy && pendingLegacyBytes != null
        LegacyVaultAction.OpenLibrary -> mutableState.value == RestoreUiStatus.Ready ||
            mutableState.value is RestoreUiStatus.Quarantined ||
            mutableState.value is RestoreUiStatus.OriginalExported
        is LegacyVaultAction.ExportOriginal -> (mutableState.value as? RestoreUiStatus.QuarantineLibrary)
            ?.listing?.archives?.any { it.id == action.id && it.sha256 == action.digest } == true
    }

    private fun clearLegacyBytesLocked() {
        pendingLegacyBytes?.fill(0)
        pendingLegacyBytes = null
    }

    private companion object {
        const val CREDENTIAL_WINDOW_MS = 120_000L
    }
}
