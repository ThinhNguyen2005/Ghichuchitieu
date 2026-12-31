package com.notepay.feature.backup

import android.content.Context
import androidx.core.content.edit
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.notepay.data.local.LedgerAuthority
import com.notepay.data.local.LedgerUiOrigin
import com.notepay.data.backup.DataExporter
import com.notepay.data.backup.RestoreCoordinator
import com.notepay.data.backup.LegacyCredentialRequest
import com.notepay.data.backup.LegacyVaultAction
import com.notepay.data.backup.RestoreBlockedException
import com.notepay.data.backup.RestoreBlockReason
import com.notepay.R
import com.notepay.core.designsystem.feedback.FeedbackDuration
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.UiFeedback
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

@HiltViewModel
class BackupRestoreViewModel @Inject constructor(
    private val dataExporter: DataExporter,
    private val restoreCoordinator: RestoreCoordinator,
    @param:ApplicationContext private val context: Context,
    private val authority: LedgerAuthority,
) : ViewModel() {

    private val ledgerOrigin = LedgerUiOrigin(authority)
    private var exportPickerOrigin: LedgerAuthority.Permit? = null
    private var importPickerOrigin: LedgerAuthority.Permit? = null

    // Capture at user launch, never when the external picker callback returns.
    fun beginExportPicker(): Boolean {
        exportPickerOrigin = ledgerOrigin.snapshot()
        return (exportPickerOrigin != null).also { if (!it) reportStalePicker() }
    }

    fun beginImportPicker(): Boolean {
        importPickerOrigin = ledgerOrigin.snapshot()
        return (importPickerOrigin != null).also { if (!it) reportStalePicker() }
    }

    fun cancelExportPicker() { exportPickerOrigin = null }
    fun cancelImportPicker() { importPickerOrigin = null }
    fun canShareExport(): Boolean = ledgerOrigin.isCurrent()

    private fun reportStalePicker() {
        _feedback.tryEmit(UiFeedback(context.getString(R.string.backup_export_failed_safe), type = FeedbackType.Error))
    }

    private val prefs by lazy {
        context.getSharedPreferences("notepay_backup", Context.MODE_PRIVATE)
    }

    private val _state = MutableStateFlow(BackupRestoreUiState())
    val state = _state.asStateFlow()

    private val _feedback = MutableSharedFlow<UiFeedback>(extraBufferCapacity = 1)
    val feedback = _feedback.asSharedFlow()

    init {
        viewModelScope.launch(Dispatchers.IO) {
            val lastBackup = loadLastBackupDate()
            _state.update { it.copy(lastBackupDate = lastBackup) }
        }
    }

    fun exportToFile(uri: Uri) {
        val origin = exportPickerOrigin.also { exportPickerOrigin = null }
        if (origin == null || authority.permit.value !== origin) {
            reportStalePicker()
            return
        }
        if (_state.value.isExporting || restoreCoordinator.state.value != com.notepay.data.backup.RestoreUiStatus.Ready) return
        _state.update { it.copy(isExporting = true) }

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val json = authority.withOrigin(origin) { dataExporter.exportToJson() }
                authority.withOrigin(origin) {
                    authority.withPortableReadExclusive {
                        context.contentResolver.openOutputStream(uri)?.use { stream ->
                            stream.bufferedWriter().use { it.write(json) }
                        } ?: throw java.io.IOException(context.getString(R.string.backup_file_write_error))
                    }
                }

                saveLastBackupDate()
                _state.update {
                    it.copy(
                        isExporting = false,
                        lastBackupDate = loadLastBackupDate(),
                        lastExportedUri = uri,
                    )
                }
                _feedback.emit(
                    UiFeedback(
                        message = context.getString(R.string.backup_export_success),
                        type = FeedbackType.Success,
                        actionLabel = context.getString(R.string.backup_share_action),
                        duration = FeedbackDuration.Long,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(isExporting = false) }
                _feedback.emit(
                    UiFeedback(
                        context.getString(if ((e as? RestoreBlockedException)?.reason == RestoreBlockReason.UNSAFE_LOCAL_SCOPE)
                            R.string.backup_restore_scope_blocked else R.string.backup_export_failed_safe),
                        type = FeedbackType.Error,
                    ),
                )
            }
        }
    }

    fun importFromFile(uri: Uri) {
        if (_state.value.isExporting) return
        val origin = importPickerOrigin.also { importPickerOrigin = null }
        if (origin == null || authority.permit.value !== origin) {
            reportStalePicker()
            return
        }
        restoreCoordinator.startImport(uri, origin)
    }

    fun requestLegacyCredential(action: LegacyVaultAction): LegacyCredentialRequest? =
        if (_state.value.isExporting) null else restoreCoordinator.requestLegacyCredential(action)

    fun finishLegacyCredential(nonce: String, result: Int) =
        restoreCoordinator.finishLegacyCredential(nonce, result)

    private fun loadLastBackupDate(): String? {
        return prefs.getString("last_backup_date", null)
    }

    private fun saveLastBackupDate() {
        val now = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())
            .format(Date())
        prefs.edit { putString("last_backup_date", now) }
    }
}
