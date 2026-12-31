package com.notepay.feature.transaction.form

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AccountBalance
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.notepay.R
import com.notepay.core.designsystem.component.effect.AppAtmosphericBackground
import com.notepay.core.designsystem.component.effect.iosCardShadow
import com.notepay.core.designsystem.feedback.FeedbackSnackbarHost
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.core.designsystem.feedback.rememberLatestFeedbackDispatcher
import com.notepay.core.designsystem.formatter.TransactionDateLabelFormatter
import com.notepay.core.designsystem.theme.AppTheme
import com.notepay.core.designsystem.theme.HomeHeroCardDarkBottom
import com.notepay.core.designsystem.theme.HomeHeroCardDarkRim
import com.notepay.core.designsystem.theme.HomeHeroCardDarkTop
import com.notepay.core.designsystem.theme.HomeHeroCardLightBottom
import com.notepay.core.designsystem.theme.HomeHeroCardLightRim
import com.notepay.core.designsystem.theme.HomeHeroCardLightTop
import com.notepay.core.designsystem.util.localizedName
import com.notepay.core.navigation.NotePayEmphasizedDecelerate
import com.notepay.core.navigation.NotePayMotion
import com.notepay.core.navigation.rememberNotePayReducedMotion
import com.notepay.domain.model.TransactionType
import com.notepay.feature.transaction.component.CategoryGridPicker
import com.notepay.feature.transaction.component.TransactionTypeSelector
import kotlin.time.Clock
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TransactionFormScreen(
    onSaved: (TransactionFormSaveResult) -> Unit,
    onBack: () -> Unit,
    onOpenAiSettings: () -> Unit = {},
    initialLaunchScan: Boolean = false,
    onClearLaunchScan: () -> Unit = {},
    viewModel: TransactionFormViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val savedTransaction by viewModel.savedTransaction.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val feedbackDispatcher = rememberLatestFeedbackDispatcher(snackbarHostState)
    val openAiSettingsLabel = stringResource(R.string.action_open_ai_settings)

    val imagePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri -> uri?.let { viewModel.onEvent(TransactionFormUiEvent.ImagePicked(it)) } }

    LaunchedEffect(initialLaunchScan) {
        if (initialLaunchScan) {
            onClearLaunchScan()
            imagePicker.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
            )
        }
    }

    val todayPrefix = stringResource(R.string.date_today_prefix)
    val yesterdayPrefix = stringResource(R.string.date_yesterday_prefix)
    val monthSuffixFmt = stringResource(R.string.date_month_suffix)
    val monthNames = stringArrayResource(R.array.months_short)

    LaunchedEffect(savedTransaction) {
        savedTransaction?.let(onSaved)
    }
    LaunchedEffect(viewModel, feedbackDispatcher, openAiSettingsLabel, onOpenAiSettings) {
        viewModel.feedback.collect { feedback ->
            val resolved = if (feedback.actionLabel == openAiSettingsLabel && feedback.onAction == null) {
                feedback.copy(onAction = onOpenAiSettings)
            } else {
                feedback
            }
            feedbackDispatcher.show(resolved)
        }
    }

    val systemTimeZone = TimeZone.currentSystemDefault()
    val dateLabel = remember(state.occurredAt, todayPrefix, yesterdayPrefix, monthSuffixFmt, monthNames) {
        TransactionDateLabelFormatter.format(
            target = state.occurredAt.toLocalDateTime(systemTimeZone).date,
            today = Clock.System.now().toLocalDateTime(systemTimeZone).date,
            todayPrefix = todayPrefix,
            yesterdayPrefix = yesterdayPrefix,
            monthSuffixFormat = monthSuffixFmt,
            monthNames = monthNames,
        )
    }

    TransactionFormContent(
        state = state,
        dateLabel = dateLabel,
        onEvent = viewModel::onEvent,
        onScanImage = {
            imagePicker.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
            )
        },
        onBack = { if (!viewModel.state.value.isSaving) onBack() },
        snackbarHostState = snackbarHostState,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TransactionFormContent(
    state: TransactionFormUiState,
    dateLabel: String,
    onEvent: (TransactionFormUiEvent) -> Unit,
    onBack: () -> Unit,
    snackbarHostState: SnackbarHostState,
    modifier: Modifier = Modifier,
    onScanImage: () -> Unit = {},
) {
    if (state.isLoading) {
        Box(modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
        return
    }

    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val feedbackDispatcher = rememberLatestFeedbackDispatcher(snackbarHostState)

    val isAddDetailsStep = !state.isEditMode && state.step == TransactionFormStep.DETAILS
    BackHandler(enabled = isAddDetailsStep || state.isSaving) {
        if (!state.isSaving) {
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
            onEvent(TransactionFormUiEvent.OpenCategorySelection)
        }
    }

    LaunchedEffect(state.isEditMode, state.step) {
        if (!state.isEditMode && state.step == TransactionFormStep.DETAILS) {
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
        }
    }

    val isLight = AppTheme.colors.isLight
    val headerPillColor = AppTheme.colors.surface.copy(alpha = if (isLight) 0.92f else 0.88f)
    val heroBrush = remember(isLight) {
        Brush.verticalGradient(
            colors = if (isLight) {
                listOf(HomeHeroCardLightTop, HomeHeroCardLightBottom)
            } else {
                listOf(HomeHeroCardDarkTop, HomeHeroCardDarkBottom)
            },
        )
    }
    val heroRimColor = if (isLight) HomeHeroCardLightRim else HomeHeroCardDarkRim
    val titleText = when {
        state.isEditMode && state.isAutoCapture -> stringResource(R.string.transaction_details_title)
        state.isEditMode -> stringResource(R.string.edit_transaction_title)
        state.step == TransactionFormStep.SELECT_CATEGORY -> stringResource(R.string.add_transaction_step_category_title)
        else -> stringResource(R.string.add_transaction_step_details_title)
    }
    val detailsAnnouncement = if (isAddDetailsStep) {
        stringResource(R.string.transaction_step_details_announced, state.category.localizedName())
    } else {
        null
    }

    Box(modifier = modifier.fillMaxSize()) {
        AppAtmosphericBackground(
            modifier = Modifier.matchParentSize(),
            forceSoftBlurOnPhoto = true,
        )

        Column(modifier = Modifier.fillMaxSize()) {
            TransactionFormHeader(
                title = titleText,
                detailsAnnouncement = detailsAnnouncement,
                isAutoCapture = state.isAutoCapture,
                isStepAnnouncementLive = !state.isEditMode,
                canGoBack = !state.isSaving,
                headerPillColor = headerPillColor,
                onBackClick = {
                    focusManager.clearFocus(force = true)
                    keyboardController?.hide()
                    if (isAddDetailsStep) {
                        onEvent(TransactionFormUiEvent.OpenCategorySelection)
                    } else {
                        onBack()
                    }
                },
            )

            // Keep form-specific validation and Retry feedback in layout,
            // rather than covering the keypad or primary Save action.
            FeedbackSnackbarHost(hostState = snackbarHostState)

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                if (state.isEditMode) {
                    EditModeFormContent(
                        state = state,
                        dateLabel = dateLabel,
                        heroBrush = heroBrush,
                        heroRimColor = heroRimColor,
                        onEvent = onEvent,
                        onShowFeedback = feedbackDispatcher::show,
                    )
                } else {
                    AddModeStepContent(
                        state = state,
                        dateLabel = dateLabel,
                        onEvent = onEvent,
                        onScanImage = onScanImage,
                        onShowFeedback = feedbackDispatcher::show,
                    )
                }
            }
        }
    }

    TransactionFormDialogs(state = state, onEvent = onEvent)
}

@Composable
private fun TransactionFormHeader(
    title: String,
    detailsAnnouncement: String?,
    isAutoCapture: Boolean,
    isStepAnnouncementLive: Boolean,
    canGoBack: Boolean,
    headerPillColor: Color,
    onBackClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Surface(
            onClick = onBackClick,
            enabled = canGoBack,
            shape = CircleShape,
            color = headerPillColor,
            border = BorderStroke(0.5.dp, AppTheme.colors.hairline),
            modifier = Modifier
                .size(48.dp)
                .iosCardShadow(shape = CircleShape, elevated = false),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = stringResource(R.string.action_back),
                    tint = AppTheme.colors.textPrimary,
                    modifier = Modifier.size(22.dp),
                )
            }
        }

        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = title,
                style = AppTheme.typography.displaySerif,
                color = AppTheme.colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics {
                    heading()
                    if (isStepAnnouncementLive) {
                        liveRegion = LiveRegionMode.Polite
                        if (!detailsAnnouncement.isNullOrBlank()) {
                            contentDescription = detailsAnnouncement
                        }
                    }
                },
            )
            if (isAutoCapture) {
                Icon(
                    imageVector = Icons.Rounded.AccountBalance,
                    contentDescription = stringResource(R.string.transaction_auto_capture_cd),
                    tint = AppTheme.colors.primary,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

@Composable
private fun AddModeStepContent(
    state: TransactionFormUiState,
    dateLabel: String,
    onEvent: (TransactionFormUiEvent) -> Unit,
    onScanImage: () -> Unit,
    onShowFeedback: (UiFeedback) -> Unit,
) {
    val reducedMotion = rememberNotePayReducedMotion()
    val slideDistancePx = with(LocalDensity.current) { NotePayMotion.contentTranslation.roundToPx() }

    AnimatedContent(
        targetState = state.step,
        transitionSpec = {
            if (reducedMotion) {
                EnterTransition.None togetherWith ExitTransition.None
            } else {
                val direction = if (targetState == TransactionFormStep.DETAILS) 1 else -1
                (
                    fadeIn(
                        tween(
                            durationMillis = NotePayMotion.contentDurationMillis,
                            easing = NotePayEmphasizedDecelerate,
                        ),
                    ) + slideInHorizontally(
                        animationSpec = tween(
                            durationMillis = NotePayMotion.contentDurationMillis,
                            easing = NotePayEmphasizedDecelerate,
                        ),
                        initialOffsetX = { direction * slideDistancePx },
                    )
                    ) togetherWith (
                    fadeOut(
                        tween(
                            durationMillis = NotePayMotion.contentFadeOutDurationMillis,
                            easing = NotePayEmphasizedDecelerate,
                        ),
                    ) + slideOutHorizontally(
                        animationSpec = tween(
                            durationMillis = NotePayMotion.contentFadeOutDurationMillis,
                            easing = NotePayEmphasizedDecelerate,
                        ),
                        targetOffsetX = { -direction * slideDistancePx },
                    )
                    )
            }
        },
        modifier = Modifier.fillMaxSize(),
        label = "TransactionFormAddStep",
    ) { targetStep ->
        val isActiveStep = targetStep == state.step
        val stepModifier = if (isActiveStep) {
            Modifier.fillMaxSize()
        } else {
            Modifier
                .fillMaxSize()
                .clearAndSetSemantics {}
        }

        when (targetStep) {
            TransactionFormStep.SELECT_CATEGORY -> AddCategorySelectionStep(
                state = state,
                onEvent = onEvent,
                modifier = stepModifier,
            )

            TransactionFormStep.DETAILS -> AddTransactionDetailsStep(
                state = state,
                dateLabel = dateLabel,
                onEvent = onEvent,
                onScanImage = onScanImage,
                onShowFeedback = onShowFeedback,
                modifier = stepModifier,
            )
        }
    }
}

@Composable
private fun AddCategorySelectionStep(
    state: TransactionFormUiState,
    onEvent: (TransactionFormUiEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .imePadding()
            .navigationBarsPadding(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TransactionTypeSelector(
            selectedType = state.type,
            onTypeChanged = { onEvent(TransactionFormUiEvent.TypeChanged(it)) },
            expenseLabel = stringResource(R.string.transaction_type_expense),
            incomeLabel = stringResource(R.string.transaction_type_income),
        )

        Surface(
            shape = AppTheme.shapes.corner24,
            color = AppTheme.colors.surface,
            border = BorderStroke(0.5.dp, AppTheme.colors.hairline),
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .iosCardShadow(shape = AppTheme.shapes.corner24, elevated = false),
        ) {
            CategoryGridPicker(
                categories = state.availableCategories,
                selectedCategory = if (state.isCategoryExplicitlySelected) state.category else null,
                isIncome = state.type == TransactionType.INCOME,
                onCategoryChanged = { onEvent(TransactionFormUiEvent.CategorySelected(it)) },
                onCreateCategory = { name, color, iconId, isIncome ->
                    onEvent(TransactionFormUiEvent.CreateCategory(name, color, iconId, isIncome))
                },
                fillAvailableHeight = true,
                isLoading = !state.hasLoadedCategories,
                showHeader = true,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(14.dp),
            )
        }
    }
}
