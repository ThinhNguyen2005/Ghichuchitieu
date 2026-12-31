package com.notepay.core.navigation

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.notepay.R
import com.notepay.data.backup.RestoreBlockReason
import com.notepay.data.backup.LegacyArchiveSummary
import com.notepay.data.backup.LegacyCredentialRequest
import com.notepay.data.backup.LegacyVaultAction
import com.notepay.data.backup.LegacyOriginalExportResult
import com.notepay.data.backup.RestorePhase
import com.notepay.data.backup.RestoreUiStatus

@Composable
internal fun RestoreRecoveryScreen(
    state: RestoreUiStatus,
    onRetryPending: () -> Unit,
    onRetryStatus: () -> Unit,
    onDismiss: () -> Unit,
    requestCredential: (LegacyVaultAction) -> LegacyCredentialRequest?,
    finishCredential: (String, Int) -> Unit,
) {
    val dismissible = state is RestoreUiStatus.Legacy || state is RestoreUiStatus.Rejected || state is RestoreUiStatus.Complete ||
        state is RestoreUiStatus.Quarantined || state is RestoreUiStatus.QuarantineLibrary ||
        state is RestoreUiStatus.OriginalExported || state == RestoreUiStatus.QuarantineFailed
    var credentialUnavailable by remember { mutableStateOf(false) }
    val credential = rememberLegacyCredentialAction(
        { action -> requestCredential(action).also { if (it != null) credentialUnavailable = false } },
        finishCredential,
    ) { credentialUnavailable = true }
    var chosenArchive by remember { mutableStateOf<LegacyArchiveSummary?>(null) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val archive = chosenArchive
        chosenArchive = null
        if (uri != null && archive != null) credential(LegacyVaultAction.ExportOriginal(archive.id, archive.sha256, uri))
    }
    BackHandler { if (dismissible) onDismiss() }
    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val title = when (state) {
                RestoreUiStatus.Checking, RestoreUiStatus.Working -> R.string.backup_restore_working_title
                is RestoreUiStatus.Pending -> R.string.backup_restore_pending_title
                is RestoreUiStatus.Legacy -> R.string.backup_legacy_preview_title
                is RestoreUiStatus.Quarantined -> R.string.backup_legacy_archived_title
                is RestoreUiStatus.QuarantineLibrary -> R.string.backup_legacy_library_title
                is RestoreUiStatus.OriginalExported -> R.string.backup_legacy_export_title
                RestoreUiStatus.QuarantineFailed -> R.string.backup_legacy_error_title
                is RestoreUiStatus.Rejected -> R.string.backup_restore_rejected_title
                is RestoreUiStatus.Complete -> R.string.backup_restore_complete_title
                RestoreUiStatus.Unknown -> R.string.backup_restore_unknown_title
                RestoreUiStatus.Ready -> R.string.backup_restore_working_title
            }
            Text(stringResource(title), style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            when (state) {
                RestoreUiStatus.Checking, RestoreUiStatus.Working -> CircularProgressIndicator()
                is RestoreUiStatus.Pending -> {
                    Text(stringResource(when {
                        state.journalUnavailable -> R.string.backup_restore_journal_unavailable
                        state.phase == RestorePhase.LEDGER_COMMITTED -> R.string.backup_restore_settings_pending
                        else -> R.string.backup_restore_platform_pending
                    }))
                    Button(onClick = onRetryPending) { Text(stringResource(R.string.backup_restore_finish_action)) }
                }
                is RestoreUiStatus.Legacy -> {
                    val p = state.preview
                    Text(stringResource(R.string.backup_legacy_preview_message, p.version, p.walletCount,
                        p.transactionCount, p.billSplitCount, p.debtCount, p.paymentCount, p.subscriptionCount))
                    Text(stringResource(R.string.backup_legacy_preview_options))
                    Text(stringResource(R.string.backup_legacy_digest, state.sizeBytes, state.sha256))
                    Button(onClick = { credential(LegacyVaultAction.ArchivePreview) }) {
                        Text(stringResource(R.string.backup_legacy_archive_action))
                    }
                    Button(onClick = onDismiss) { Text(stringResource(R.string.action_back)) }
                }
                is RestoreUiStatus.Quarantined -> {
                    Text(stringResource(R.string.backup_legacy_archived_message))
                    Text(stringResource(R.string.backup_legacy_digest, state.archive.sizeBytes, state.archive.sha256))
                    Button(onClick = { credential(LegacyVaultAction.OpenLibrary) }) {
                        Text(stringResource(R.string.backup_legacy_library_title))
                    }
                    Button(onClick = onDismiss) { Text(stringResource(R.string.action_back)) }
                }
                is RestoreUiStatus.QuarantineLibrary -> {
                    Text(stringResource(R.string.backup_legacy_library_message))
                    if (state.listing.archives.isEmpty()) Text(stringResource(R.string.backup_legacy_library_empty))
                    if (state.listing.unreadableCount > 0) {
                        Text(stringResource(R.string.backup_legacy_unreadable_count, state.listing.unreadableCount))
                    }
                    for (entry in state.listing.archives) {
                        val q = entry.preview
                        Text(stringResource(R.string.backup_legacy_preview_message, q.version, q.walletCount,
                            q.transactionCount, q.billSplitCount, q.debtCount, q.paymentCount, q.subscriptionCount))
                        Text(stringResource(R.string.backup_legacy_digest, entry.sizeBytes, entry.sha256))
                        Button(onClick = {
                            chosenArchive = entry
                            export.launch("NotePay_Legacy_${entry.id}.json")
                        }) { Text(stringResource(R.string.backup_legacy_export_action)) }
                    }
                    Button(onClick = onDismiss) { Text(stringResource(R.string.action_back)) }
                }
                is RestoreUiStatus.OriginalExported -> {
                    Text(stringResource(if (state.result == LegacyOriginalExportResult.VERIFIED)
                        R.string.backup_legacy_export_verified else R.string.backup_legacy_export_unverified))
                    Button(onClick = { credential(LegacyVaultAction.OpenLibrary) }) {
                        Text(stringResource(R.string.backup_legacy_library_title))
                    }
                    Button(onClick = onDismiss) { Text(stringResource(R.string.action_back)) }
                }
                RestoreUiStatus.QuarantineFailed -> {
                    Text(stringResource(R.string.backup_legacy_error_message))
                    Button(onClick = onDismiss) { Text(stringResource(R.string.action_back)) }
                }
                is RestoreUiStatus.Rejected -> {
                    Text(stringResource(when (state.reason) {
                        RestoreBlockReason.UNSAFE_LOCAL_SCOPE -> R.string.backup_restore_scope_blocked
                        RestoreBlockReason.RESTORE_PENDING -> R.string.backup_restore_pending_title
                        RestoreBlockReason.STORAGE_UNAVAILABLE -> R.string.backup_restore_unknown_message
                        RestoreBlockReason.INVALID_BACKUP -> R.string.backup_restore_invalid_file
                    }))
                    Button(onClick = onDismiss) { Text(stringResource(R.string.action_back)) }
                }
                is RestoreUiStatus.Complete -> {
                    Text(stringResource(if (state.widgetRequestFailed) R.string.backup_restore_widget_warning
                        else R.string.backup_restore_complete_message))
                    Button(onClick = onDismiss) { Text(stringResource(R.string.action_back)) }
                }
                RestoreUiStatus.Unknown -> {
                    Text(stringResource(R.string.backup_restore_unknown_message))
                    Button(onClick = onRetryStatus) { Text(stringResource(R.string.storage_retry)) }
                }
                RestoreUiStatus.Ready -> Unit
            }
            if (credentialUnavailable) Text(stringResource(R.string.backup_legacy_credential_unavailable))
        }
    }
}
