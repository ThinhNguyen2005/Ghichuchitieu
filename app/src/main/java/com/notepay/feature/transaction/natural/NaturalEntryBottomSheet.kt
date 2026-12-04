package com.notepay.feature.transaction.natural

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountBalanceWallet
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.notepay.R
import com.notepay.core.designsystem.component.effect.NotePayModalBottomSheet
import com.notepay.core.designsystem.feedback.FeedbackSnackbarOverlay
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.core.designsystem.feedback.rememberLatestFeedbackDispatcher
import com.notepay.core.designsystem.formatter.TransactionDateLabelFormatter
import com.notepay.core.designsystem.theme.AppTheme
import com.notepay.core.platform.speech.AndroidVoiceInputController
import com.notepay.core.platform.speech.VoiceInputState
import com.notepay.core.platform.speech.VoiceTranscriptPostProcessor
import com.notepay.domain.model.Wallet
import com.notepay.domain.natural.NaturalTransactionDraft
import com.notepay.feature.transaction.component.sheet.WalletPickerSheet
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock

/**
 * ModalBottomSheet độc lập để nhập nhanh nhiều giao dịch bằng giọng nói hoặc câu tiếng Việt tự nhiên.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NaturalEntryBottomSheet(
    onDismiss: () -> Unit,
    onFeedback: (UiFeedback) -> Unit,
    modifier: Modifier = Modifier,
    onOpenAiSettings: () -> Unit = {},
    viewModel: NaturalEntryViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val snackbarHostState = remember { SnackbarHostState() }
    val feedbackDispatcher = rememberLatestFeedbackDispatcher(snackbarHostState)
    val openAiSettingsLabel = stringResource(R.string.action_open_ai_settings)
    fun showEntryError(message: String) {
        feedbackDispatcher.show(UiFeedback(message, type = FeedbackType.Error))
    }
    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val languageTag = remember(configuration) {
        val locales = configuration.locales
        val primary = if (locales.isEmpty) null else locales[0]
        primary?.toLanguageTag()?.takeIf { it.isNotBlank() } ?: "vi-VN"
    }
    val voicePrompt = stringResource(R.string.natural_entry_voice_prompt)
    val permissionDeniedMsg = stringResource(R.string.natural_entry_voice_permission_denied)
    val voiceUnavailableMsg = stringResource(R.string.natural_entry_voice_unavailable)

    val voiceController = remember(context, viewModel) {
        AndroidVoiceInputController(
            context = context,
            onPartialTranscript = viewModel::onVoicePartialTranscript,
            onFinalTranscript = viewModel::onVoiceFinalTranscript,
        )
    }
    val voiceState by voiceController.state.collectAsStateWithLifecycle()

    DisposableEffect(voiceController) {
        onDispose { voiceController.destroy() }
    }

    val speechActivityLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val matches = result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                .orEmpty()
            val confidences = result.data?.getFloatArrayExtra(RecognizerIntent.EXTRA_CONFIDENCE_SCORES)
            val spoken = VoiceTranscriptPostProcessor.selectBestCandidate(matches, confidences)
            if (spoken != null) {
                viewModel.onVoiceFinalTranscript(spoken)
            } else {
                viewModel.onVoiceSessionEnded()
            }
        } else {
            viewModel.onVoiceSessionEnded()
        }
    }

    val startVoiceRecognition = {
        keyboardController?.hide()
        viewModel.onVoiceSessionStarted()
        if (!voiceController.startListening(languageTag = languageTag, prompt = voicePrompt)) {
            try {
                speechActivityLauncher.launch(
                    voiceController.buildRecognizerIntent(
                        languageTag = languageTag,
                        prompt = voicePrompt,
                    ),
                )
            } catch (_: ActivityNotFoundException) {
                viewModel.onVoiceSessionEnded()
                showEntryError(voiceUnavailableMsg)
            }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            startVoiceRecognition()
        } else {
            showEntryError(permissionDeniedMsg)
        }
    }

    val voiceError = voiceState.error
    val voiceErrorMsg = voiceError?.let { stringResource(it.toStringRes()) }
    LaunchedEffect(voiceError, voiceErrorMsg) {
        if (voiceError != null && voiceErrorMsg != null) {
            showEntryError(voiceErrorMsg)
            viewModel.onVoiceSessionEnded()
            voiceController.clearError()
        }
    }

    var showWalletPicker by remember { mutableStateOf(false) }

    LaunchedEffect(viewModel, feedbackDispatcher, openAiSettingsLabel, onOpenAiSettings) {
        viewModel.feedback.collect { feedback ->
            val resolved = if (feedback.actionLabel == openAiSettingsLabel && feedback.onAction == null) {
                feedback.copy(onAction = onOpenAiSettings)
            } else {
                feedback
            }
            if (resolved.type == FeedbackType.Success) {
                onFeedback(resolved)
                onDismiss()
            } else {
                feedbackDispatcher.show(resolved)
            }
        }
    }

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }

    val cancelVoiceSession = {
        if (voiceState.isListening) {
            voiceController.cancel()
        }
        viewModel.onVoiceSessionEnded()
    }

    val handleDismiss = {
        cancelVoiceSession()
        keyboardController?.hide()
        viewModel.reset()
        onDismiss()
    }

    NotePayModalBottomSheet(
        onDismissRequest = handleDismiss,
        sheetState = sheetState,
        modifier = modifier,
    ) {
        Box(Modifier.fillMaxWidth()) {
            NaturalEntrySheetContent(
                state = state,
                voiceState = voiceState,
                focusRequester = focusRequester,
                onInputChanged = { input ->
                    if (voiceState.isListening) {
                        voiceController.cancel()
                        viewModel.onVoiceSessionEnded()
                    }
                    viewModel.onInputChanged(input)
                },
                onToggleVoice = {
                    if (voiceState.isListening) {
                        voiceController.stopListening()
                    } else if (
                        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                        PackageManager.PERMISSION_GRANTED
                    ) {
                        startVoiceRecognition()
                    } else {
                        permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                },
                onOpenWalletPicker = { showWalletPicker = true },
                onAnalyzeWithAi = {
                    cancelVoiceSession()
                    keyboardController?.hide()
                    viewModel.onAnalyzeWithAi()
                },
                onUpdateDraft = viewModel::onUpdateDraft,
                onRemoveDraft = viewModel::onRemoveDraft,
                onSaveAllDrafts = {
                    cancelVoiceSession()
                    keyboardController?.hide()
                    viewModel.onSaveAllDrafts()
                },
                onClose = handleDismiss,
            )
            FeedbackSnackbarOverlay(hostState = snackbarHostState)
        }
    }

    if (showWalletPicker && state.availableWallets.size > 1) {
        WalletPickerSheet(
            wallets = state.availableWallets,
            selectedWalletId = state.selectedWalletId,
            onWalletSelected = { id ->
                viewModel.onWalletSelected(id)
                showWalletPicker = false
            },
            onDismiss = { showWalletPicker = false },
        )
    }
}

@Composable
private fun NaturalEntrySheetContent(
    state: NaturalEntryUiState,
    voiceState: VoiceInputState,
    focusRequester: FocusRequester,
    onInputChanged: (String) -> Unit,
    onToggleVoice: () -> Unit,
    onOpenWalletPicker: () -> Unit,
    onAnalyzeWithAi: () -> Unit,
    onUpdateDraft: (NaturalTransactionDraft) -> Unit,
    onRemoveDraft: (String) -> Unit,
    onSaveAllDrafts: () -> Unit,
    onClose: () -> Unit,
) {
    var editingDraftId by remember { mutableStateOf<String?>(null) }
    val today = remember { Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).date }
    val keyboardController = LocalSoftwareKeyboardController.current
    val todayPrefix = stringResource(R.string.date_today_prefix)
    val yesterdayPrefix = stringResource(R.string.date_yesterday_prefix)
    val monthSuffixFmt = stringResource(R.string.date_month_suffix)
    val monthNames = stringArrayResource(R.array.months_short)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = 16.dp)
            .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        NaturalEntryHeader(
            selectedWallet = state.selectedWallet,
            canSwitchWallet = state.availableWallets.size > 1,
            onOpenWalletPicker = onOpenWalletPicker,
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = state.rawInput,
                onValueChange = onInputChanged,
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(focusRequester),
                placeholder = {
                    Text(
                        text = stringResource(R.string.natural_entry_placeholder),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                shape = AppTheme.shapes.input,
                minLines = 2,
                maxLines = 3,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { keyboardController?.hide() }),
            )

            VoiceMicButton(
                isListening = voiceState.isListening,
                rmsNormalized = voiceState.rmsNormalized,
                enabled = !state.isSavingBatch && !state.isAiLoading,
                onClick = onToggleVoice,
            )
        }

        if (voiceState.isListening) {
            VoiceListeningIndicatorRow()
        }

        if (state.drafts.isNotEmpty()) {
            PreviewHeaderRow(
                draftCount = state.drafts.size,
                source = state.source,
            )

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 260.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(items = state.drafts, key = { it.id }) { draft ->
                    val dateText = remember(draft.date, todayPrefix, yesterdayPrefix, monthSuffixFmt, monthNames) {
                        TransactionDateLabelFormatter.format(
                            target = draft.date,
                            today = today,
                            todayPrefix = todayPrefix,
                            yesterdayPrefix = yesterdayPrefix,
                            monthSuffixFormat = monthSuffixFmt,
                            monthNames = monthNames,
                        )
                    }
                    NaturalDraftPreviewCard(
                        draft = draft,
                        dateLabel = dateText,
                        isEditing = editingDraftId == draft.id,
                        availableCategories = state.availableCategories,
                        onToggleEdit = {
                            editingDraftId = if (editingDraftId == draft.id) null else draft.id
                        },
                        onUpdateDraft = onUpdateDraft,
                        onRemoveDraft = {
                            if (editingDraftId == draft.id) editingDraftId = null
                            onRemoveDraft(draft.id)
                        },
                    )
                }
            }
        }

        if (state.showAiFallbackNotice) {
            Text(
                text = stringResource(R.string.natural_entry_ai_fallback_notice),
                style = MaterialTheme.typography.bodySmall,
                color = AppTheme.colors.textSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (state.isAiAvailable && state.rawInput.isNotBlank()) {
            DeepAiAnalyzeButton(
                isLoading = state.isAiLoading,
                highlighted = state.needsAiFallback,
                onClick = onAnalyzeWithAi,
            )
        }

        NaturalEntryBottomAction(
            draftCount = state.drafts.size,
            isSavingBatch = state.isSavingBatch,
            isAiLoading = state.isAiLoading,
            onSaveAllDrafts = onSaveAllDrafts,
            onClose = onClose,
        )
    }
}

@Composable
private fun NaturalEntryHeader(
    selectedWallet: Wallet?,
    canSwitchWallet: Boolean,
    onOpenWalletPicker: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.natural_entry_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = AppTheme.colors.textPrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )

        if (selectedWallet != null) {
            Surface(
                onClick = onOpenWalletPicker,
                enabled = canSwitchWallet,
                shape = AppTheme.shapes.capsule,
                color = AppTheme.colors.surfaceRaised,
                border = BorderStroke(0.5.dp, AppTheme.colors.hairline),
                modifier = Modifier.defaultMinSize(minHeight = 48.dp),
            ) {
                Row(
                    modifier = Modifier
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                        .widthIn(max = 156.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AccountBalanceWallet,
                        contentDescription = null,
                        tint = AppTheme.colors.textSecondary,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = selectedWallet.name,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium,
                        color = AppTheme.colors.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (canSwitchWallet) {
                        Icon(
                            imageVector = Icons.Rounded.KeyboardArrowDown,
                            contentDescription = stringResource(R.string.wallet_picker_title),
                            tint = AppTheme.colors.textSecondary,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun NaturalEntryBottomAction(
    draftCount: Int,
    isSavingBatch: Boolean,
    isAiLoading: Boolean,
    onSaveAllDrafts: () -> Unit,
    onClose: () -> Unit,
) {
    if (draftCount > 0) {
        Button(
            onClick = onSaveAllDrafts,
            enabled = !isSavingBatch && !isAiLoading,
            shape = AppTheme.shapes.capsule,
            colors = ButtonDefaults.buttonColors(
                containerColor = AppTheme.colors.ink,
                contentColor = AppTheme.colors.onInk,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 48.dp),
        ) {
            if (isSavingBatch) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = AppTheme.colors.onInk,
                )
            } else {
                Text(
                    text = pluralStringResource(R.plurals.natural_entry_save_all, draftCount, draftCount),
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    } else {
        OutlinedButton(
            onClick = onClose,
            shape = AppTheme.shapes.capsule,
            border = BorderStroke(1.dp, AppTheme.colors.borderStrong),
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 48.dp),
        ) {
            Text(
                text = stringResource(R.string.action_close),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
