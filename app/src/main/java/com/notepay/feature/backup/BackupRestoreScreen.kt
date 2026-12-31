package com.notepay.feature.backup

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.rounded.Backup
import androidx.compose.material.icons.rounded.FileDownload
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.notepay.R
import com.notepay.core.designsystem.component.effect.AppAtmosphericBackground
import com.notepay.core.designsystem.component.effect.iosCardShadow
import com.notepay.core.designsystem.feedback.FeedbackSnackbarHost
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.NotePayStatusBanner
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.core.designsystem.feedback.showFeedback
import com.notepay.core.designsystem.theme.AppTheme
import com.notepay.core.navigation.rememberLegacyCredentialAction
import com.notepay.data.backup.LegacyVaultAction
import com.notepay.feature.assets.export.ExportReportBottomSheet
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackupRestoreScreen(
    onBack: () -> Unit,
    viewModel: BackupRestoreViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var credentialUnavailable by remember { mutableStateOf(false) }
    val legacyCredential = rememberLegacyCredentialAction(
        { action -> viewModel.requestLegacyCredential(action).also { if (it != null) credentialUnavailable = false } },
        viewModel::finishLegacyCredential,
    ) { credentialUnavailable = true }
    val shareBackupLabel = stringResource(R.string.backup_share_action)
    val shareTitle = stringResource(R.string.export_share_chooser_title)
    var showConfirmDialog by remember { mutableStateOf(false) }
    var pendingImportUri by remember { mutableStateOf<Uri?>(null) }
    var isExportReportSheetVisible by rememberSaveable { mutableStateOf(false) }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json"),
    ) { uri: Uri? ->
        if (uri == null) viewModel.cancelExportPicker() else viewModel.exportToFile(uri)
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) viewModel.cancelImportPicker()
        uri?.let {
            pendingImportUri = it
            showConfirmDialog = true
        }
    }

    LaunchedEffect(viewModel, shareBackupLabel, shareTitle) {
        viewModel.feedback.collect { feedback: UiFeedback ->
            val resolved = if (feedback.actionLabel == shareBackupLabel && feedback.onAction == null) {
                val exportedUri = viewModel.state.value.lastExportedUri
                if (exportedUri != null && viewModel.canShareExport()) {
                    feedback.copy(
                        onAction = {
                            if (viewModel.canShareExport()) runCatching {
                                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                    type = "application/json"
                                    putExtra(Intent.EXTRA_STREAM, exportedUri)
                                    clipData = ClipData.newRawUri(null, exportedUri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                val chooserIntent = Intent.createChooser(sendIntent, shareTitle).apply {
                                    clipData = ClipData.newRawUri(null, exportedUri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(chooserIntent)
                            }
                        },
                    )
                } else {
                    feedback
                }
            } else {
                feedback
            }
            snackbarHostState.showFeedback(resolved)
        }
    }

    if (showConfirmDialog) {
        BackupRestoreConfirmDialog(
            onDismiss = { showConfirmDialog = false; viewModel.cancelImportPicker() },
            onConfirm = {
                showConfirmDialog = false
                pendingImportUri?.let { viewModel.importFromFile(it) }
            },
        )
    }

    Box(modifier = Modifier.fillMaxSize()) {
        AppAtmosphericBackground(
            modifier = Modifier.matchParentSize(),
            forceSoftBlurOnPhoto = true,
        )

        Scaffold(
            containerColor = Color.Transparent,
            topBar = {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                    title = {
                        Text(
                            text = stringResource(R.string.settings_backup_restore_title),
                            style = AppTheme.typography.displaySerif,
                            color = AppTheme.colors.textPrimary,
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.action_back),
                                tint = AppTheme.colors.textPrimary,
                            )
                        }
                    },
                )
            },
            snackbarHost = { FeedbackSnackbarHost(snackbarHostState) },
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                NotePayStatusBanner(
                    visible = state.isExporting,
                    message = stringResource(R.string.backup_pending_export_banner),
                    type = FeedbackType.Pending,
                )
                NotePayStatusBanner(
                    visible = state.isImporting,
                    message = stringResource(R.string.backup_pending_import_banner),
                    type = FeedbackType.Pending,
                )

                BackupSectionTitle(text = stringResource(R.string.backup_section_all_data))

                BackupCard(
                    icon = Icons.Rounded.Backup,
                    title = stringResource(R.string.backup_export_title),
                    description = stringResource(R.string.backup_export_description),
                    color = MaterialTheme.colorScheme.primary,
                    isLoading = state.isExporting,
                    onClick = {
                        val dateFormat = SimpleDateFormat("yyyyMMdd_HHmm", Locale.getDefault())
                        if (viewModel.beginExportPicker()) exportLauncher.launch("NotePay_Backup_${dateFormat.format(Date())}.json")
                    },
                )

                BackupCard(
                    icon = Icons.Rounded.Restore,
                    title = stringResource(R.string.backup_import_title),
                    description = stringResource(R.string.backup_import_description),
                    color = MaterialTheme.colorScheme.error,
                    isLoading = state.isImporting,
                    onClick = {
                        if (viewModel.beginImportPicker()) importLauncher.launch(
                            arrayOf("application/json", "text/plain", "application/octet-stream"),
                        )
                    },
                )

                BackupCard(
                    icon = Icons.Rounded.Backup,
                    title = stringResource(R.string.backup_legacy_library_title),
                    description = stringResource(R.string.backup_legacy_library_description),
                    color = MaterialTheme.colorScheme.secondary,
                    isLoading = state.isExporting,
                    onClick = { legacyCredential(LegacyVaultAction.OpenLibrary) },
                )
                if (credentialUnavailable) {
                    NotePayStatusBanner(
                        visible = true,
                        message = stringResource(R.string.backup_legacy_credential_unavailable),
                        type = FeedbackType.Warning,
                    )
                }

                if (state.lastBackupDate != null) {
                    Text(
                        text = stringResource(R.string.backup_last_backup_format, state.lastBackupDate.orEmpty()),
                        style = MaterialTheme.typography.bodySmall,
                        color = AppTheme.colors.textSecondary,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }

                Spacer(Modifier.height(8.dp))

                BackupSectionTitle(text = stringResource(R.string.backup_section_report_export))

                BackupCard(
                    icon = Icons.Rounded.FileDownload,
                    title = stringResource(R.string.backup_export_report_title),
                    description = stringResource(R.string.backup_export_report_description),
                    color = MaterialTheme.colorScheme.secondary,
                    isLoading = false,
                    onClick = { isExportReportSheetVisible = true },
                )
            }
        }
    }

    if (isExportReportSheetVisible) {
        ExportReportBottomSheet(
            onDismiss = { isExportReportSheetVisible = false },
            onFeedback = { feedback -> snackbarHostState.showFeedback(feedback) },
        )
    }
}

@Composable
private fun BackupSectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.Bold,
        color = AppTheme.colors.textSecondary,
        modifier = Modifier
            .padding(horizontal = 4.dp, vertical = 2.dp)
            .semantics { heading() },
    )
}

@Composable
private fun BackupRestoreConfirmDialog(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.backup_restore_confirm_title)) },
        text = { Text(stringResource(R.string.backup_restore_confirm_message)) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.backup_restore_action), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

@Composable
private fun BackupCard(
    icon: ImageVector,
    title: String,
    description: String,
    color: Color,
    isLoading: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        enabled = !isLoading,
        shape = AppTheme.shapes.corner20,
        color = AppTheme.colors.surface,
        border = BorderStroke(0.5.dp, AppTheme.colors.hairline),
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .iosCardShadow(shape = AppTheme.shapes.corner20, elevated = false),
    ) {
        Row(
            modifier = Modifier.padding(20.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .background(color.copy(alpha = 0.12f), AppTheme.shapes.circle),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = color,
                    modifier = Modifier.size(26.dp),
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = AppTheme.colors.textPrimary,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = AppTheme.colors.textSecondary,
                    lineHeight = MaterialTheme.typography.bodySmall.lineHeight * 1.15,
                )
            }

            if (isLoading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(24.dp),
                    strokeWidth = 2.dp,
                )
            }
        }
    }
}
