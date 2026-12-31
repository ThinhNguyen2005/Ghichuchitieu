package com.notepay.feature.transaction.form

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountBalanceWallet
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.notepay.R
import com.notepay.core.designsystem.component.effect.iosCardShadow
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.NotePayStatusBanner
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.core.designsystem.theme.AppTheme
import com.notepay.core.designsystem.util.localizedName
import com.notepay.domain.model.TransactionType
import com.notepay.feature.category.mapper.CategoryAvatar
import com.notepay.feature.transaction.component.TransactionAmountDisplay
import com.notepay.feature.transaction.component.TransactionNoteField
import com.notepay.feature.transaction.component.TransactionNumericKeypad
import com.notepay.feature.transaction.component.TransactionPrimarySaveButton
import com.notepay.feature.transaction.form.validation.FieldError

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AddTransactionDetailsStep(
    state: TransactionFormUiState,
    dateLabel: String,
    onEvent: (TransactionFormUiEvent) -> Unit,
    onScanImage: () -> Unit,
    onShowFeedback: (UiFeedback) -> Unit,
    modifier: Modifier = Modifier,
) {
    val categoryName = state.category.localizedName()
    val changeCategoryLabel = stringResource(R.string.action_change_category)
    val typeLabel = if (state.type == TransactionType.INCOME) {
        stringResource(R.string.transaction_type_income)
    } else {
        stringResource(R.string.transaction_type_expense)
    }
    val amountInvalidMsg = stringResource(R.string.transaction_validation_amount)
    val noteTooLongMsg = stringResource(R.string.transaction_note_too_long)
    val noWritableWallet = stringResource(R.string.transaction_no_writable_wallet)
    val noWritableWalletDesc = stringResource(R.string.transaction_no_writable_wallet_desc)
    val noOtherWallet = stringResource(R.string.transaction_no_other_wallet)
    val selectedWallet = state.availableWallets.firstOrNull { it.id == state.walletId }
    val hasAmountError = state.calcState.error != null ||
        FieldError.AMOUNT_EMPTY in state.errors ||
        FieldError.AMOUNT_INVALID in state.errors
    val hasWalletError = FieldError.WALLET_MISSING in state.errors
    val isLight = AppTheme.colors.isLight
    val categoryColor = Color(state.category.colorArgb)
    val isImeVisible = WindowInsets.isImeVisible

    Column(
        modifier = modifier
            .imePadding()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(top = 4.dp, bottom = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.Top),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 2.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Column(
                    modifier = Modifier
                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                        .clip(AppTheme.shapes.corner20)
                        .semantics(mergeDescendants = true) {
                            contentDescription = "$categoryName, $typeLabel"
                        }
                        .clickable(
                            role = Role.Button,
                            onClickLabel = changeCategoryLabel,
                            onClick = { onEvent(TransactionFormUiEvent.OpenCategorySelection) },
                        )
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Box(
                            modifier = Modifier
                                .size(84.dp)
                                .drawBehind {
                                    val radius = size.minDimension * 0.5f
                                    drawCircle(
                                        brush = Brush.radialGradient(
                                            colorStops = arrayOf(
                                                0f to categoryColor.copy(alpha = if (isLight) 0.18f else 0.26f),
                                                0.55f to categoryColor.copy(alpha = if (isLight) 0.05f else 0.08f),
                                                1f to Color.Transparent,
                                            ),
                                            center = center,
                                            radius = radius,
                                        ),
                                        radius = radius,
                                        center = center,
                                    )
                                },
                        )
                        Box(contentAlignment = Alignment.BottomEnd) {
                            CategoryAvatar(
                                category = state.category,
                                size = 60.dp,
                                iconSize = 28.dp,
                            )
                            Box(
                                modifier = Modifier
                                    .size(20.dp)
                                    .clip(CircleShape)
                                    .background(AppTheme.colors.surface)
                                    .border(0.75.dp, AppTheme.colors.hairline, CircleShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Edit,
                                    contentDescription = null,
                                    tint = AppTheme.colors.textPrimary,
                                    modifier = Modifier.size(11.dp),
                                )
                            }
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = categoryName,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = AppTheme.colors.textPrimary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Icon(
                            imageVector = Icons.Rounded.KeyboardArrowDown,
                            contentDescription = null,
                            tint = AppTheme.colors.textSecondary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }

                TransactionAmountDisplay(
                    amountInput = state.displayExpression,
                    rawAmountForMagnitude = state.previewAmountMajorUnits,
                    hasError = hasAmountError,
                    showTitle = false,
                    modifier = Modifier.semantics {
                        if (hasAmountError) {
                            error(amountInvalidMsg)
                        }
                    },
                )

                if (state.isImageScanning || state.imageScanMessage != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(top = 2.dp),
                    ) {
                        if (state.isImageScanning) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                                color = AppTheme.colors.primary,
                            )
                        }
                        state.imageScanMessage?.let { msg ->
                            Text(
                                text = msg,
                                style = MaterialTheme.typography.bodySmall,
                                color = AppTheme.colors.textSecondary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TransactionNoteField(
                    value = state.note,
                    onValueChange = { onEvent(TransactionFormUiEvent.NoteChanged(it)) },
                    label = stringResource(R.string.transaction_field_note),
                    placeholder = stringResource(R.string.transaction_field_note_placeholder),
                    isError = FieldError.NOTE_TOO_LONG in state.errors,
                    errorText = noteTooLongMsg,
                    modifier = Modifier.fillMaxWidth(),
                )
                QuickNoteAndScanRow(
                    isIncome = state.type == TransactionType.INCOME,
                    currentNote = state.note,
                    isScanning = state.isImageScanning,
                    onSelectNote = { onEvent(TransactionFormUiEvent.NoteChanged(it)) },
                    onScanImage = onScanImage,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DetailsActionChip(
                    icon = Icons.Rounded.CalendarMonth,
                    text = dateLabel,
                    isError = false,
                    onClick = { onEvent(TransactionFormUiEvent.SetDatePickerVisible(true)) },
                )

                DetailsActionChip(
                    icon = Icons.Rounded.AccountBalanceWallet,
                    text = selectedWallet?.name ?: noWritableWallet,
                    isError = hasWalletError,
                    onClick = {
                        when {
                            state.availableWallets.isEmpty() -> onShowFeedback(
                                UiFeedback(noWritableWalletDesc, type = FeedbackType.Warning),
                            )
                            state.availableWallets.size > 1 -> onEvent(TransactionFormUiEvent.SetWalletPickerVisible(true))
                            else -> onShowFeedback(UiFeedback(noOtherWallet, type = FeedbackType.Info))
                        }
                    },
                    modifier = Modifier.weight(1f, fill = false),
                )
            }

            if (state.availableWallets.isEmpty() && !state.hasReadOnlyWalletsOnly) {
                Text(
                    text = noWritableWalletDesc,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (hasWalletError) AppTheme.colors.error else AppTheme.colors.textSecondary,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp)
                        .semantics {
                            if (hasWalletError) error(noWritableWalletDesc)
                        },
                )
            }

            NotePayStatusBanner(
                visible = state.isSelectedWalletReadOnly || state.hasReadOnlyWalletsOnly,
                message = stringResource(R.string.shared_wallet_viewer_cannot_write),
                type = FeedbackType.Warning,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if (!isImeVisible) {
            QuickAmountPresetRow(
                selectedAmountMajorUnits = state.previewAmountMajorUnits,
                onSelectAmount = { onEvent(TransactionFormUiEvent.QuickAmountSelected(it)) },
                modifier = Modifier.padding(bottom = 8.dp),
            )
            TransactionNumericKeypad(
                activeOperator = state.activePendingOperator,
                isAmountLocked = false,
                onKey = { onEvent(TransactionFormUiEvent.CalcKeyPressed(it)) },
                onBackspaceLong = { onEvent(TransactionFormUiEvent.BackspaceLong) },
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(10.dp))
        }

        TransactionPrimarySaveButton(
            label = stringResource(R.string.action_add_transaction),
            canSave = state.canSave,
            isSaving = state.isSaving,
            onClick = {
                TransactionSaveTrace.record(TransactionSaveTrace.Step.BUTTON_DISPATCHED)
                onEvent(TransactionFormUiEvent.Save)
            },
            modifier = Modifier.padding(bottom = 12.dp),
        )
    }
}

@Composable
private fun QuickNoteAndScanRow(
    isIncome: Boolean,
    currentNote: String,
    isScanning: Boolean,
    onSelectNote: (String) -> Unit,
    onScanImage: () -> Unit,
) {
    val chips = if (isIncome) {
        listOf(
            stringResource(R.string.transaction_quick_note_salary),
            stringResource(R.string.transaction_quick_note_bonus),
            stringResource(R.string.transaction_quick_note_refund),
        )
    } else {
        listOf(
            stringResource(R.string.transaction_quick_note_breakfast),
            stringResource(R.string.transaction_quick_note_lunch),
            stringResource(R.string.transaction_quick_note_coffee),
            stringResource(R.string.transaction_quick_note_fuel),
            stringResource(R.string.transaction_quick_note_groceries),
        )
    }
    val shape = AppTheme.shapes.capsule
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Surface(
            onClick = onScanImage,
            enabled = !isScanning,
            shape = CircleShape,
            color = AppTheme.colors.surface,
            border = BorderStroke(0.5.dp, AppTheme.colors.hairline),
            modifier = Modifier
                .size(48.dp)
                .iosCardShadow(shape = CircleShape, elevated = false),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Rounded.PhotoLibrary,
                    contentDescription = stringResource(R.string.cd_scan_receipt_inline),
                    tint = AppTheme.colors.primary,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        Row(
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            chips.forEach { suggestion ->
                val selected = currentNote.trim().equals(suggestion, ignoreCase = true)
                Surface(
                    onClick = { onSelectNote(suggestion) },
                    shape = shape,
                    color = if (selected) AppTheme.colors.sand else AppTheme.colors.surface,
                    border = BorderStroke(
                        width = 0.5.dp,
                        color = if (selected) AppTheme.colors.sand else AppTheme.colors.hairline,
                    ),
                    modifier = Modifier.defaultMinSize(minHeight = 40.dp),
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = suggestion,
                            style = AppTheme.typography.labelMedium,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            color = if (selected) AppTheme.colors.onSand else AppTheme.colors.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickAmountPresetRow(
    selectedAmountMajorUnits: Long,
    onSelectAmount: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val presets = remember {
        listOf(
            20_000L to "20k",
            50_000L to "50k",
            100_000L to "100k",
            200_000L to "200k",
            500_000L to "500k",
        )
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        presets.forEach { (amountVnd, label) ->
            val selected = selectedAmountMajorUnits == amountVnd
            Surface(
                onClick = { onSelectAmount(amountVnd) },
                shape = AppTheme.shapes.capsule,
                color = if (selected) AppTheme.colors.sand else AppTheme.colors.surface,
                border = BorderStroke(
                    width = 0.5.dp,
                    color = if (selected) AppTheme.colors.sand else AppTheme.colors.hairline,
                ),
                modifier = Modifier.defaultMinSize(minHeight = 40.dp),
            ) {
                Box(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        style = AppTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                        color = if (selected) AppTheme.colors.onSand else AppTheme.colors.textPrimary,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun DetailsActionChip(
    icon: ImageVector,
    text: String,
    isError: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isLight = AppTheme.colors.isLight
    val shape = AppTheme.shapes.corner12
    Surface(
        onClick = onClick,
        shape = shape,
        color = AppTheme.colors.surface.copy(alpha = if (isLight) 0.94f else 0.88f),
        border = BorderStroke(
            width = if (isError) 1.dp else 0.5.dp,
            color = if (isError) AppTheme.colors.error else AppTheme.colors.hairline,
        ),
        modifier = modifier
            .defaultMinSize(minHeight = 48.dp)
            .iosCardShadow(shape = shape, elevated = false),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (isError) AppTheme.colors.error else AppTheme.colors.primary,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = text,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = if (isError) AppTheme.colors.error else AppTheme.colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
