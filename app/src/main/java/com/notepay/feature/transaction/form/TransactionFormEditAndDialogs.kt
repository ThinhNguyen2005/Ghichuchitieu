package com.notepay.feature.transaction.form

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.notepay.R
import com.notepay.core.designsystem.component.effect.iosCardShadow
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.NotePayStatusBanner
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.core.designsystem.theme.AppTheme
import com.notepay.domain.model.TransactionType
import com.notepay.feature.transaction.component.CalcKey
import com.notepay.feature.transaction.component.CategoryQuickSelectionRow
import com.notepay.feature.transaction.component.NotePreviewChip
import com.notepay.feature.transaction.component.TransactionAmountDisplay
import com.notepay.feature.transaction.component.TransactionCustomKeypad
import com.notepay.feature.transaction.component.TransactionSuggestionChipRow
import com.notepay.feature.transaction.component.TransactionTypeSelector
import com.notepay.feature.transaction.component.TransactionWalletField
import com.notepay.feature.transaction.component.sheet.CategoryPickerSheet
import com.notepay.feature.transaction.component.sheet.NoteQuickEntrySheet
import com.notepay.feature.transaction.component.sheet.WalletPickerSheet
import kotlin.time.Instant

@Composable
internal fun EditModeFormContent(
    state: TransactionFormUiState,
    dateLabel: String,
    heroBrush: Brush,
    heroRimColor: Color,
    onEvent: (TransactionFormUiEvent) -> Unit,
    onShowFeedback: (UiFeedback) -> Unit,
) {
    val fieldWallet = stringResource(R.string.transaction_field_wallet)
    val noWalletSelected = stringResource(R.string.transaction_no_wallet_selected)
    val noOtherWalletMsg = stringResource(R.string.transaction_no_other_wallet)
    val expenseLabel = stringResource(R.string.transaction_type_expense)
    val incomeLabel = stringResource(R.string.transaction_type_income)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .navigationBarsPadding(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
        Surface(
            shape = AppTheme.shapes.corner28,
            color = Color.Transparent,
            border = BorderStroke(1.dp, heroRimColor),
            modifier = Modifier
                .fillMaxWidth()
                .iosCardShadow(shape = AppTheme.shapes.corner28, elevated = true),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(heroBrush)
                    .padding(horizontal = 16.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                TransactionTypeSelector(
                    selectedType = state.type,
                    onTypeChanged = { onEvent(TransactionFormUiEvent.TypeChanged(it)) },
                    expenseLabel = expenseLabel,
                    incomeLabel = incomeLabel,
                )

                TransactionAmountDisplay(
                    amountInput = state.displayExpression,
                    rawAmountForMagnitude = state.previewAmountMajorUnits,
                    hasError = state.calcState.error != null,
                )

                if (state.isAutoCapture) {
                    Text(
                        text = stringResource(R.string.transaction_auto_capture_amount_locked),
                        style = MaterialTheme.typography.bodySmall,
                        color = AppTheme.colors.textSecondary,
                        modifier = Modifier.align(Alignment.CenterHorizontally),
                    )
                }
            }
        }

        Surface(
            shape = AppTheme.shapes.corner20,
            color = AppTheme.colors.surface,
            border = BorderStroke(0.5.dp, AppTheme.colors.hairline),
            modifier = Modifier
                .fillMaxWidth()
                .iosCardShadow(shape = AppTheme.shapes.corner20, elevated = false),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val suggested = state.suggestedCategory
                if (suggested != null) {
                    TransactionSuggestionChipRow(
                        suggestedCategory = suggested,
                        reason = state.suggestionReason,
                        isApplied = suggested == state.category,
                        onSelect = { onEvent(TransactionFormUiEvent.CategorySelected(it)) },
                    )
                }

                CategoryQuickSelectionRow(
                    categories = state.availableCategories,
                    selectedCategory = state.category,
                    isIncome = state.type == TransactionType.INCOME,
                    onCategoryChanged = { onEvent(TransactionFormUiEvent.CategorySelected(it)) },
                    onSeeAllClick = { onEvent(TransactionFormUiEvent.SetCategoryPickerVisible(true)) },
                )
            }
        }

        val selectedWallet = state.availableWallets.firstOrNull { it.id == state.walletId }
        TransactionWalletField(
            label = fieldWallet,
            value = selectedWallet?.name ?: noWalletSelected,
            onClick = {
                if (state.availableWallets.size > 1) {
                    onEvent(TransactionFormUiEvent.SetWalletPickerVisible(true))
                } else {
                    onShowFeedback(UiFeedback(noOtherWalletMsg, type = FeedbackType.Info))
                }
            },
        )

        NotePayStatusBanner(
            visible = state.isSelectedWalletReadOnly,
            message = stringResource(R.string.shared_wallet_viewer_cannot_write),
            type = FeedbackType.Warning,
            modifier = Modifier.fillMaxWidth(),
        )

        if (state.note.isNotBlank()) {
            NotePreviewChip(
                note = state.note,
                onClick = { onEvent(TransactionFormUiEvent.SetNoteSheetVisible(true)) },
            )
        }
        }

        TransactionCustomKeypad(
            dateLabel = dateLabel,
            noteLabel = state.note.take(14).ifBlank { "" },
            canSave = state.canSave,
            isSaving = state.isSaving,
            activeOperator = state.activePendingOperator,
            isAmountLocked = state.isAutoCapture,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            onKey = { key ->
                when (key) {
                    CalcKey.Date -> onEvent(TransactionFormUiEvent.SetDatePickerVisible(true))
                    CalcKey.Note -> onEvent(TransactionFormUiEvent.SetNoteSheetVisible(true))
                    CalcKey.Save -> onEvent(TransactionFormUiEvent.Save)
                    else -> onEvent(TransactionFormUiEvent.CalcKeyPressed(key))
                }
            },
            onBackspaceLong = { onEvent(TransactionFormUiEvent.BackspaceLong) },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TransactionFormDialogs(
    state: TransactionFormUiState,
    onEvent: (TransactionFormUiEvent) -> Unit,
) {
    val cancelLabel = stringResource(R.string.action_cancel)
    val doneLabel = stringResource(R.string.action_done)

    if (state.isDatePickerOpen) {
        val datePickerState = rememberDatePickerState(
            initialSelectedDateMillis = state.occurredAt.toEpochMilliseconds(),
        )
        DatePickerDialog(
            onDismissRequest = { onEvent(TransactionFormUiEvent.SetDatePickerVisible(false)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        datePickerState.selectedDateMillis?.let { millis ->
                            onEvent(TransactionFormUiEvent.DateChanged(Instant.fromEpochMilliseconds(millis)))
                        }
                        onEvent(TransactionFormUiEvent.SetDatePickerVisible(false))
                    },
                ) { Text(doneLabel) }
            },
            dismissButton = {
                TextButton(onClick = { onEvent(TransactionFormUiEvent.SetDatePickerVisible(false)) }) {
                    Text(cancelLabel)
                }
            },
        ) {
            DatePicker(state = datePickerState)
        }
    }

    if (state.isWalletPickerOpen) {
        WalletPickerSheet(
            wallets = state.availableWallets,
            selectedWalletId = state.walletId,
            onWalletSelected = { id ->
                onEvent(TransactionFormUiEvent.WalletChanged(id))
                onEvent(TransactionFormUiEvent.SetWalletPickerVisible(false))
            },
            onDismiss = { onEvent(TransactionFormUiEvent.SetWalletPickerVisible(false)) },
        )
    }

    if (state.isCategoryPickerOpen) {
        CategoryPickerSheet(
            categories = state.availableCategories,
            selectedCategory = state.category,
            isIncome = state.type == TransactionType.INCOME,
            onCategoryChanged = {
                onEvent(TransactionFormUiEvent.CategorySelected(it))
                onEvent(TransactionFormUiEvent.SetCategoryPickerVisible(false))
            },
            onDismiss = { onEvent(TransactionFormUiEvent.SetCategoryPickerVisible(false)) },
            onCreateCategory = { name, color, iconId, isIncome ->
                onEvent(TransactionFormUiEvent.CreateCategory(name, color, iconId, isIncome))
            },
        )
    }

    if (state.isNoteSheetOpen) {
        NoteQuickEntrySheet(
            currentNote = state.note,
            onNoteChanged = { onEvent(TransactionFormUiEvent.NoteChanged(it)) },
            onDismiss = { onEvent(TransactionFormUiEvent.SetNoteSheetVisible(false)) },
        )
    }
}
