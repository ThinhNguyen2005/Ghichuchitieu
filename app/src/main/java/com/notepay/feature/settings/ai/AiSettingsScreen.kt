package com.notepay.feature.settings.ai

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForwardIos
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.ReceiptLong
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.notepay.R
import com.notepay.core.designsystem.component.effect.NotePayModalBottomSheet
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.NotePayStatusBanner
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.core.designsystem.theme.AppTheme
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AiSettingsScreen(
    modifier: Modifier = Modifier,
    onBack: () -> Unit,
    onFeedback: suspend (UiFeedback) -> Boolean = { false },
    viewModel: AiSettingsViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val testState by viewModel.testState.collectAsStateWithLifecycle()
    val apiKeySaveState by viewModel.apiKeySaveState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    val apiKeySavedMsg = stringResource(R.string.feedback_ai_api_key_saved)
    val apiKeyClearedMsg = stringResource(R.string.feedback_ai_api_key_cleared)
    val apiKeySaveFailureMsg = stringResource(R.string.ai_key_save_failure)

    var showApiKeySheet by rememberSaveable { mutableStateOf(false) }
    var showModelPickerSheet by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(apiKeySaveState, showApiKeySheet) {
        when (apiKeySaveState) {
            ApiKeySaveState.Saved -> if (!showApiKeySheet) {
                onFeedback(UiFeedback(apiKeySavedMsg, type = FeedbackType.Success))
                viewModel.resetApiKeySaveState()
            }
            ApiKeySaveState.Cleared -> if (!showApiKeySheet) {
                onFeedback(UiFeedback(apiKeyClearedMsg, type = FeedbackType.Info))
                viewModel.resetApiKeySaveState()
            }
            ApiKeySaveState.Failure -> if (!showApiKeySheet) {
                onFeedback(UiFeedback(apiKeySaveFailureMsg, type = FeedbackType.Error))
                viewModel.resetApiKeySaveState()
            }
            else -> Unit
        }
    }

    if (showApiKeySheet) {
        val editor = rememberApiKeyEditorState()
        val editorScope = rememberCoroutineScope()
        DisposableEffect(viewModel) {
            onDispose { viewModel.resetTestState() }
        }
        val apiKeyInput = editor.input(uiState.apiKey)
        ApiKeyBottomSheet(
            apiKeyInput = apiKeyInput,
            isApiKeyVisible = editor.isVisible,
            testState = testState,
            apiKeySaveState = apiKeySaveState,
            onApiKeyChange = {
                editor.edit(it)
                viewModel.setApiKey(it)
            },
            onToggleVisibility = editor::toggleVisibility,
            onPasteFromClipboard = {
                editorScope.launch {
                    val clip = clipboard.getClipEntry()
                        ?.clipData
                        ?.takeIf { it.itemCount > 0 }
                        ?.getItemAt(0)
                        ?.coerceToText(context)
                        ?.toString()
                        .orEmpty()
                    ensureActive()
                    if (clip.isNotBlank()) {
                        editor.edit(clip)
                        viewModel.setApiKey(clip)
                    }
                }
            },
            onClearKey = {
                editor.edit("")
                viewModel.setApiKey("")
            },
            onTestKey = { viewModel.testApiKey(apiKeyInput) },
            onFeedback = { feedback -> scope.launch { onFeedback(feedback) } },
            onDismissRequest = {
                viewModel.resetTestState()
                showApiKeySheet = false
            },
        )
    }

    if (showModelPickerSheet) {
        ModelPickerBottomSheet(
            selectedModel = uiState.cloudModelName,
            availableModels = uiState.availableModels,
            onModelSelect = { model ->
                viewModel.setCloudModelName(model)
                scope.launch {
                    onFeedback(
                        UiFeedback(
                            message = resources.getString(R.string.feedback_ai_model_updated, model),
                            type = FeedbackType.Success,
                        ),
                    )
                }
            },
            onDismissRequest = { showModelPickerSheet = false },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.ai_settings_title),
                        fontWeight = FontWeight.Bold,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.action_back),
                        )
                    }
                },
            )
        },
        modifier = modifier.fillMaxSize(),
    ) { paddingValues ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues),
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = 16.dp,
                bottom = 40.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            // Header: AI Engine Overview Card (Phong cách UserProfileHeaderCard của Utilities)
            item {
                AiEngineHeaderCard(
                    isNanoAvailable = uiState.isGeminiNanoAvailable,
                )
            }

            // Section 1: CÔNG CỤ AI
            item {
                SectionHeader(title = stringResource(R.string.ai_section_cloud))
                Spacer(modifier = Modifier.height(8.dp))
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = AppTheme.shapes.corner20,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        AiSettingRow(
                            icon = Icons.Rounded.Cloud,
                            iconTint = MaterialTheme.colorScheme.primary,
                            title = stringResource(R.string.ai_cloud_toggle_title),
                            subtitle = stringResource(R.string.ai_cloud_toggle_desc),
                            trailing = {
                                Switch(
                                    checked = uiState.cloudAiEnabled,
                                    onCheckedChange = { viewModel.setCloudAiEnabled(it) },
                                )
                            },
                        )
                        ItemDivider()
                        AiSettingRow(
                            icon = Icons.AutoMirrored.Rounded.ReceiptLong,
                            iconTint = AppTheme.colors.warning,
                            title = stringResource(R.string.ai_smart_receipt_title),
                            subtitle = stringResource(R.string.ai_smart_receipt_desc),
                            trailing = {
                                Switch(
                                    checked = uiState.smartReceiptAiEnabled,
                                    onCheckedChange = { viewModel.setSmartReceiptAiEnabled(it) },
                                )
                            },
                        )
                    }
                }
            }

            // Section 2: MÔ HÌNH & KẾT NỐI
            item {
                SectionHeader(title = stringResource(R.string.ai_model_selection_title))
                Spacer(modifier = Modifier.height(8.dp))
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = AppTheme.shapes.corner20,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        AiSettingRow(
                            icon = Icons.Rounded.Psychology,
                            iconTint = MaterialTheme.colorScheme.tertiary,
                            title = stringResource(R.string.ai_model_selection_title),
                            subtitle = uiState.cloudModelName,
                            onClick = { showModelPickerSheet = true },
                            trailing = {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.ArrowForwardIos,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.outlineVariant,
                                    modifier = Modifier.size(14.dp),
                                )
                            },
                        )
                        ItemDivider()
                        val maskedKey = if (uiState.apiKey.isNullOrBlank()) {
                            stringResource(R.string.ai_api_key_hint)
                        } else {
                            "••••••••••••••••"
                        }
                        AiSettingRow(
                            icon = Icons.Rounded.Key,
                            iconTint = AppTheme.colors.success,
                            title = stringResource(R.string.ai_api_key_label),
                            subtitle = maskedKey,
                            onClick = { showApiKeySheet = true },
                            trailing = {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.ArrowForwardIos,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.outlineVariant,
                                    modifier = Modifier.size(14.dp),
                                )
                            },
                        )
                    }
                }
            }

            // Section 3: BẢO MẬT & QUYỀN RIÊNG TƯ
            item {
                SectionHeader(title = stringResource(R.string.ai_section_privacy))
                Spacer(modifier = Modifier.height(8.dp))
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = AppTheme.shapes.corner20,
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    ),
                    elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(AppTheme.shapes.corner12)
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Shield,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.ai_section_privacy),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = stringResource(R.string.ai_privacy_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                lineHeight = MaterialTheme.typography.bodySmall.lineHeight * 1.25,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AiEngineHeaderCard(
    isNanoAvailable: Boolean,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = AppTheme.shapes.corner20,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(54.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.tertiary.copy(alpha = 0.12f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.AutoAwesome,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.size(28.dp),
                )
            }

            Spacer(modifier = Modifier.width(14.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.ai_nano_banner_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(3.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(if (isNanoAvailable) AppTheme.colors.success else AppTheme.colors.warning),
                    )
                    Text(
                        text = stringResource(
                            if (isNanoAvailable) R.string.ai_nano_banner_ready
                            else R.string.ai_nano_banner_unsupported
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Spacer(modifier = Modifier.width(8.dp))

            Icon(
                imageVector = if (isNanoAvailable) Icons.Rounded.CheckCircle else Icons.Rounded.Warning,
                contentDescription = null,
                tint = if (isNanoAvailable) AppTheme.colors.success else MaterialTheme.colorScheme.error,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 4.dp),
    )
}

@Composable
private fun ItemDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(start = 70.dp, end = 16.dp),
        thickness = 0.5.dp,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
    )
}

@Composable
private fun AiSettingRow(
    icon: ImageVector,
    iconTint: Color,
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    trailing: @Composable () -> Unit,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(AppTheme.shapes.corner12)
                .background(iconTint.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(22.dp),
            )
        }

        Spacer(modifier = Modifier.width(14.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Spacer(modifier = Modifier.width(8.dp))
        trailing()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ApiKeyBottomSheet(
    apiKeyInput: String,
    isApiKeyVisible: Boolean,
    testState: ApiKeyTestState,
    apiKeySaveState: ApiKeySaveState,
    onApiKeyChange: (String) -> Unit,
    onToggleVisibility: () -> Unit,
    onPasteFromClipboard: () -> Unit,
    onClearKey: () -> Unit,
    onTestKey: () -> Unit,
    onFeedback: (UiFeedback) -> Unit,
    onDismissRequest: () -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    NotePayModalBottomSheet(
        onDismissRequest = onDismissRequest,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.ai_api_key_label),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                TextButton(onClick = onDismissRequest) {
                    Text(
                        text = stringResource(R.string.action_done),
                        fontWeight = FontWeight.Bold,
                    )
                }
            }

            ApiKeyInputField(
                apiKeyInput = apiKeyInput,
                isApiKeyVisible = isApiKeyVisible,
                onApiKeyChange = onApiKeyChange,
                onToggleVisibility = onToggleVisibility,
                onClearKey = onClearKey,
                onPasteFromClipboard = onPasteFromClipboard,
            )

            // Clickable Link to AI Studio
            Row(
                modifier = Modifier
                    .defaultMinSize(minHeight = 48.dp)
                    .clip(AppTheme.shapes.corner12)
                    .clickable {
                        try {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, "https://aistudio.google.com/app/apikey".toUri()),
                            )
                        } catch (_: ActivityNotFoundException) {
                            onFeedback(
                                UiFeedback(
                                    message = resources.getString(R.string.ai_open_browser_unavailable),
                                    type = FeedbackType.Warning,
                                ),
                            )
                        }
                    }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = stringResource(R.string.ai_api_key_supporting),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    textDecoration = TextDecoration.Underline,
                )
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(14.dp),
                )
            }

            // Test Connection Button
            OutlinedButton(
                onClick = onTestKey,
                enabled = testState !is ApiKeyTestState.Testing && apiKeyInput.isNotBlank(),
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp),
            ) {
                if (testState is ApiKeyTestState.Testing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.settings_ai_api_key_testing))
                } else {
                    Icon(
                        imageVector = Icons.Rounded.AutoAwesome,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.settings_ai_api_key_test))
                }
            }

            // Test feedback banner
            val isTestSuccess = testState == ApiKeyTestState.Success
            val isSaveFailure = apiKeySaveState == ApiKeySaveState.Failure
            val isTestFailure = testState is ApiKeyTestState.Failure
            val testMessage = when (testState) {
                ApiKeyTestState.Success -> stringResource(R.string.ai_test_success)
                is ApiKeyTestState.Failure -> if (testState.isEmpty) {
                    stringResource(R.string.ai_test_empty_key)
                } else {
                    stringResource(R.string.ai_test_failure)
                }
                else -> ""
            }
            NotePayStatusBanner(
                visible = isTestSuccess || isTestFailure || isSaveFailure,
                message = if (isSaveFailure) stringResource(R.string.ai_key_save_failure) else testMessage,
                type = if (isTestSuccess && !isSaveFailure) FeedbackType.Success else FeedbackType.Error,
                actionLabel = if (!isSaveFailure && isTestFailure && apiKeyInput.isNotBlank()) {
                    stringResource(R.string.action_retry)
                } else {
                    null
                },
                onAction = onTestKey,
            )
            Spacer(modifier = Modifier.height(8.dp))
        }
    }
}

/** The credential field stays password-typed even during a deliberate visual reveal. */
@Composable
internal fun ApiKeyInputField(
    apiKeyInput: String,
    isApiKeyVisible: Boolean,
    onApiKeyChange: (String) -> Unit,
    onToggleVisibility: () -> Unit,
    onClearKey: () -> Unit,
    onPasteFromClipboard: () -> Unit,
) {
    OutlinedTextField(
        value = apiKeyInput,
        onValueChange = onApiKeyChange,
        label = { Text(stringResource(R.string.ai_api_key_label)) },
        placeholder = { Text(stringResource(R.string.ai_api_key_hint)) },
        visualTransformation = if (isApiKeyVisible) VisualTransformation.None
        else PasswordVisualTransformation(),
        trailingIcon = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onToggleVisibility) {
                    Icon(
                        imageVector = if (isApiKeyVisible) Icons.Rounded.VisibilityOff
                        else Icons.Rounded.Visibility,
                        contentDescription = stringResource(
                            if (isApiKeyVisible) R.string.cd_hide_api_key else R.string.cd_show_api_key,
                        ),
                    )
                }
                if (apiKeyInput.isNotEmpty()) {
                    IconButton(onClick = onClearKey) {
                        Icon(
                            imageVector = Icons.Rounded.Clear,
                            contentDescription = stringResource(R.string.action_delete),
                        )
                    }
                } else {
                    IconButton(onClick = onPasteFromClipboard) {
                        Icon(
                            imageVector = Icons.Rounded.ContentPaste,
                            contentDescription = stringResource(R.string.ai_api_key_paste),
                        )
                    }
                }
            }
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth().semantics { password() },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelPickerBottomSheet(
    selectedModel: String,
    availableModels: List<String>,
    onModelSelect: (String) -> Unit,
    onDismissRequest: () -> Unit,
) {
    NotePayModalBottomSheet(
        onDismissRequest = onDismissRequest,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.ai_model_selection_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(bottom = 8.dp),
            )

            availableModels.forEach { model ->
                val isSelected = model == selectedModel
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(AppTheme.shapes.corner12)
                        .clickable {
                            onModelSelect(model)
                            onDismissRequest()
                        }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = model,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                        color = if (isSelected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurface,
                    )
                    if (isSelected) {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}
