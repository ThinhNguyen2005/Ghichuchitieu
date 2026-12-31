package com.notepay.feature.backup

import android.content.Context
import android.net.Uri
import androidx.core.content.edit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.notepay.R
import com.notepay.core.common.AppLogger
import com.notepay.core.common.DiagnosticEvent
import com.notepay.core.designsystem.feedback.FeedbackDuration
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.data.backup.DataExporter
import com.notepay.data.backup.DataImporter
import com.notepay.di.IoDispatcher
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

@HiltViewModel
class BackupRestoreViewModel @Inject constructor(
    private val dataExporter: DataExporter,
    private val dataImporter: DataImporter,
    @param:ApplicationContext private val context: Context,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : ViewModel() {

    private val prefs by lazy {
        context.getSharedPreferences("notepay_backup", Context.MODE_PRIVATE)
    }

    private val _state = MutableStateFlow(BackupRestoreUiState())
    val state = _state.asStateFlow()

    private val _feedback = MutableSharedFlow<UiFeedback>(extraBufferCapacity = 1)
    val feedback = _feedback.asSharedFlow()

    init {
        viewModelScope.launch(ioDispatcher) {
            val lastBackup = loadLastBackupDate()
            _state.update { it.copy(lastBackupDate = lastBackup) }
        }
    }

    fun exportToFile(uri: Uri) {
        if (_state.value.isExporting) return
        _state.update { it.copy(isExporting = true) }

        viewModelScope.launch(ioDispatcher) {
            try {
                val json = dataExporter.exportToJson()
                context.contentResolver.openOutputStream(uri)?.use { stream ->
                    stream.bufferedWriter().use { it.write(json) }
                } ?: throw java.io.IOException(context.getString(R.string.backup_file_write_error))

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
            } catch (_: Exception) {
                AppLogger.record(DiagnosticEvent.BACKUP_EXPORT_FAILED)
                _state.update { it.copy(isExporting = false) }
                _feedback.emit(
                    UiFeedback(
                        context.getString(R.string.backup_export_error),
                        type = FeedbackType.Error,
                    ),
                )
            }
        }
    }

    fun importFromFile(uri: Uri) {
        if (_state.value.isImporting) return
        _state.update { it.copy(isImporting = true) }

        viewModelScope.launch(ioDispatcher) {
            try {
                val json = dataImporter.readFromFile(uri)
                dataImporter.importFromJson(json)
                _state.update { it.copy(isImporting = false) }
                _feedback.emit(
                    UiFeedback(
                        context.getString(R.string.backup_restore_success),
                        type = FeedbackType.Success,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                AppLogger.record(DiagnosticEvent.BACKUP_IMPORT_FAILED)
                _state.update { it.copy(isImporting = false) }
                _feedback.emit(
                    UiFeedback(
                        context.getString(R.string.backup_import_error),
                        type = FeedbackType.Error,
                    ),
                )
            }
        }
    }

    private fun loadLastBackupDate(): String? {
        return prefs.getString("last_backup_date", null)
    }

    private fun saveLastBackupDate() {
        val now = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())
            .format(Date())
        prefs.edit { putString("last_backup_date", now) }
    }
}
