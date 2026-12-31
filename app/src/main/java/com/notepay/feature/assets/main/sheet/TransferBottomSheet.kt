package com.notepay.feature.assets.main.sheet

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.notepay.R
import com.notepay.core.designsystem.component.effect.BottomSheetGlass
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.NotePayStatusBanner
import com.notepay.core.designsystem.theme.AppTheme
import com.notepay.core.designsystem.util.VietnamCurrencyVisualTransformation
import com.notepay.core.navigation.NotePayAnimatedVisibility
import com.notepay.core.navigation.rememberNotePayHaptic
import com.notepay.core.navigation.shakeOnError
import com.notepay.domain.model.CurrencyConverter
import com.notepay.feature.assets.main.TransferError
import com.notepay.feature.assets.main.TransferFormState
import com.notepay.feature.assets.main.TransferValidation
import com.notepay.feature.assets.main.WalletAssetItem
import com.notepay.feature.assets.main.validateTransfer
import java.math.BigDecimal
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TransferBottomSheet(
    form: TransferFormState,
    wallets: List<WalletAssetItem>,
    onDismiss: () -> Unit,
    onFromWalletChange: (Long) -> Unit,
    onToWalletChange: (Long) -> Unit,
    onAmountChange: (String) -> Unit,
    onNoteChange: (String) -> Unit,
    onConfirm: () -> Unit,
    rates: Map<String, BigDecimal>? = null,
) {
    val performHaptic = rememberNotePayHaptic()
    var amountTouched by remember { mutableStateOf(false) }
    var amountErrorTrigger by remember { mutableIntStateOf(0) }
    var submitErrorTrigger by remember { mutableIntStateOf(0) }

    // Một nguồn xác thực duy nhất cho cả nút xác nhận lẫn lỗi từng trường: nút không thể bật
    // khi dữ liệu sai, và lỗi không thể hiện khi dữ liệu đã hợp lệ.
    val validation = remember(form.fromWalletId, form.toWalletId, form.amountInput, wallets, rates) {
        validateTransfer(
            fromWalletId = form.fromWalletId,
            toWalletId = form.toWalletId,
            amountInput = form.amountInput,
            wallets = wallets,
            rates = rates,
        )
    }
    val valid = validation as? TransferValidation.Valid
    val invalid = validation as? TransferValidation.Invalid
    val sourceCurrencyCode = remember(wallets, form.fromWalletId) {
        wallets.firstOrNull { it.wallet.id == form.fromWalletId }
            ?.wallet
            ?.currencyCode
            ?.uppercase(Locale.ROOT)
            ?: "VND"
    }
    val targetWallets = remember(wallets, form.fromWalletId) {
        wallets.filter { it.wallet.id != form.fromWalletId }
    }
    val walletErrorText = when {
        invalid?.walletError == null -> null
        wallets.size < 2 -> stringResource(R.string.assets_transfer_need_two_wallets)
        else -> stringResource(R.string.feedback_transfer_same_wallet)
    }
    val statusErrorMessage = when {
        invalid?.permissionError == TransferError.SharedTransferUnsupported ||
            form.submitError == TransferError.SharedTransferUnsupported ->
            stringResource(R.string.feedback_transfer_shared_unavailable)
        invalid?.permissionError != null || form.submitError == TransferError.PermissionDenied ->
            stringResource(R.string.feedback_transfer_permission_denied)
        invalid?.rateError != null || form.submitError == TransferError.MissingExchangeRate ->
            stringResource(R.string.feedback_transfer_missing_rate)
        form.submitError != null ->
            stringResource(R.string.feedback_transfer_failed)
        else -> null
    }
    val isAmountInvalidWhileTyping = invalid?.amountError != null && form.amountInput.isNotBlank()
    val isAmountError = invalid?.amountError != null && (form.amountInput.isNotBlank() || amountTouched)

    LaunchedEffect(isAmountInvalidWhileTyping) {
        if (isAmountInvalidWhileTyping) {
            amountErrorTrigger++
        }
    }
    LaunchedEffect(form.submitError) {
        if (form.submitError != null) {
            submitErrorTrigger++
        }
    }

    BottomSheetGlass(
        visible = true,
        onDismissRequest = onDismiss,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                // Bàn phím số che mất nút xác nhận trên máy nhỏ: cho sheet cuộn được và nhường
                // chỗ cho IME thay vì đẩy nút ra ngoài tầm với.
                .verticalScroll(rememberScrollState())
                .imePadding()
                .padding(horizontal = AppTheme.dimensions.spaceExtraLarge, vertical = AppTheme.dimensions.spaceSmall)
                .padding(bottom = AppTheme.dimensions.spaceMassive),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.assets_transfer_dialog_title),
                    style = AppTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = AppTheme.colors.textPrimary,
                )
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(AppTheme.dimensions.minTouchTarget),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = stringResource(R.string.action_close),
                        tint = AppTheme.colors.textSecondary,
                    )
                }
            }

            Spacer(modifier = Modifier.height(AppTheme.dimensions.spaceLarge))

            Text(
                text = stringResource(R.string.assets_transfer_from_wallet),
                style = AppTheme.typography.labelMedium,
                color = AppTheme.colors.textSecondary,
            )
            Spacer(modifier = Modifier.height(AppTheme.dimensions.spaceSmall))
            WalletChoiceRow(
                wallets = wallets,
                selectedId = form.fromWalletId,
                enabled = !form.isSubmitting,
                onSelect = onFromWalletChange,
            )

            Spacer(modifier = Modifier.height(AppTheme.dimensions.spaceLarge))

            Text(
                text = stringResource(R.string.assets_transfer_to_wallet),
                style = AppTheme.typography.labelMedium,
                color = AppTheme.colors.textSecondary,
            )
            Spacer(modifier = Modifier.height(AppTheme.dimensions.spaceSmall))
            WalletChoiceRow(
                // Ví nguồn không thể đồng thời là ví đích nên không mời chọn lại nó.
                wallets = targetWallets,
                selectedId = form.toWalletId,
                enabled = !form.isSubmitting,
                onSelect = onToWalletChange,
            )

            NotePayAnimatedVisibility(visible = walletErrorText != null) {
                Column {
                    Spacer(modifier = Modifier.height(AppTheme.dimensions.spaceSmall))
                    Text(
                        text = walletErrorText.orEmpty(),
                        style = AppTheme.typography.labelMedium,
                        color = AppTheme.colors.error,
                    )
                }
            }

            Spacer(modifier = Modifier.height(AppTheme.dimensions.spaceLarge))

            TransferAmountField(
                amountInput = form.amountInput,
                sourceCurrencyCode = sourceCurrencyCode,
                enabled = !form.isSubmitting,
                isError = isAmountError,
                errorTrigger = amountErrorTrigger,
                onValueChange = {
                    amountTouched = true
                    onAmountChange(it)
                },
            )

            TransferFxPreviewRow(valid = valid)

            Spacer(modifier = Modifier.height(AppTheme.dimensions.spaceLarge))

            // Note input
            Text(
                text = stringResource(R.string.assets_transfer_note),
                style = AppTheme.typography.labelMedium,
                color = AppTheme.colors.textSecondary,
            )
            Spacer(modifier = Modifier.height(AppTheme.dimensions.spaceSmall))
            OutlinedTextField(
                value = form.note,
                onValueChange = onNoteChange,
                modifier = Modifier.fillMaxWidth(),
                enabled = !form.isSubmitting,
                shape = AppTheme.shapes.corner16,
                placeholder = { Text(stringResource(R.string.assets_transfer_note_hint), color = AppTheme.colors.textMuted) },
                singleLine = true,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = AppTheme.colors.ink,
                    unfocusedBorderColor = AppTheme.colors.border,
                    cursorColor = AppTheme.colors.ink,
                ),
            )

            NotePayStatusBanner(
                visible = statusErrorMessage != null,
                message = statusErrorMessage.orEmpty(),
                type = FeedbackType.Error,
                modifier = Modifier
                    .padding(top = AppTheme.dimensions.spaceMedium)
                    .shakeOnError(submitErrorTrigger),
            )

            Spacer(modifier = Modifier.height(AppTheme.dimensions.spaceExtraLarge))

            Button(
                onClick = {
                    performHaptic(HapticFeedbackType.TextHandleMove)
                    onConfirm()
                },
                // Bật nút khi và chỉ khi validateTransfer đã trả về Valid, nên dữ liệu gửi đi
                // chính là dữ liệu đã qua kiểm tra.
                enabled = valid != null && !form.isSubmitting,
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 56.dp),
                shape = AppTheme.shapes.capsule,
                colors = ButtonDefaults.buttonColors(
                    containerColor = AppTheme.colors.ink,
                    contentColor = AppTheme.colors.onInk,
                    disabledContainerColor = AppTheme.colors.surfaceSunken,
                    disabledContentColor = AppTheme.colors.textMuted,
                ),
            ) {
                if (form.isSubmitting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        color = AppTheme.colors.onInk,
                    )
                } else {
                    Text(
                        text = stringResource(R.string.assets_transfer_confirm_btn),
                        style = AppTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
    }
}

@Composable
private fun TransferAmountField(
    amountInput: String,
    sourceCurrencyCode: String,
    enabled: Boolean,
    isError: Boolean,
    errorTrigger: Int,
    onValueChange: (String) -> Unit,
) {
    val isVnd = sourceCurrencyCode == "VND"
    val isZeroDecimal = sourceCurrencyCode in CurrencyConverter.zeroDecimalCurrencies
    val vndTransformation = remember { VietnamCurrencyVisualTransformation() }
    val currencySuffix = remember(sourceCurrencyCode) {
        if (isVnd) {
            null
        } else {
            val info = CurrencyConverter.getCurrencyInfo(sourceCurrencyCode)
            if (info.symbol.equals(info.code, ignoreCase = true)) {
                info.code
            } else {
                "${info.symbol} ${info.code}"
            }
        }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.assets_transfer_amount),
            style = AppTheme.typography.labelMedium,
            color = AppTheme.colors.textSecondary,
        )
        Spacer(modifier = Modifier.height(AppTheme.dimensions.spaceSmall))
        OutlinedTextField(
            value = amountInput,
            onValueChange = onValueChange,
            modifier = Modifier
                .fillMaxWidth()
                .shakeOnError(errorTrigger),
            enabled = enabled,
            shape = AppTheme.shapes.corner16,
            placeholder = { Text(stringResource(R.string.transfer_amount_placeholder), color = AppTheme.colors.textMuted) },
            suffix = currencySuffix?.let { label ->
                {
                    Text(
                        text = label,
                        style = AppTheme.typography.labelMedium,
                        color = AppTheme.colors.textSecondary,
                    )
                }
            },
            keyboardOptions = KeyboardOptions(
                keyboardType = if (isZeroDecimal) KeyboardType.Number else KeyboardType.Decimal,
            ),
            singleLine = true,
            isError = isError,
            supportingText = {
                NotePayAnimatedVisibility(visible = isError) {
                    Text(
                        text = stringResource(R.string.feedback_transfer_invalid_amount),
                        style = AppTheme.typography.labelMedium,
                    )
                }
            },
            visualTransformation = if (isVnd) vndTransformation else VisualTransformation.None,
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = AppTheme.colors.ink,
                unfocusedBorderColor = AppTheme.colors.border,
                cursorColor = AppTheme.colors.ink,
            ),
        )
    }
}

@Composable
private fun TransferFxPreviewRow(valid: TransferValidation.Valid?) {
    val isCrossCurrency = valid != null &&
        !valid.from.wallet.currencyCode.equals(valid.to.wallet.currencyCode, ignoreCase = true)
    NotePayAnimatedVisibility(visible = isCrossCurrency) {
        if (valid != null) {
            val fromFormatted = CurrencyConverter.formatForeignAmount(
                amountCents = valid.outgoingAmount.amountInCents,
                currencyCode = valid.from.wallet.currencyCode,
            )
            val toFormatted = CurrencyConverter.formatForeignAmount(
                amountCents = valid.incomingAmount.amountInCents,
                currencyCode = valid.to.wallet.currencyCode,
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = AppTheme.dimensions.spaceSmall)
                    .background(AppTheme.colors.surfaceSunken, AppTheme.shapes.corner12)
                    .border(0.5.dp, AppTheme.colors.hairline, AppTheme.shapes.corner12)
                    .padding(
                        horizontal = AppTheme.dimensions.spaceMedium,
                        vertical = AppTheme.dimensions.spaceSmall,
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.assets_transfer_fx_preview, fromFormatted, toFormatted),
                    style = AppTheme.typography.labelMedium,
                    color = AppTheme.colors.textSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * Hàng chọn ví: mỗi lựa chọn hiện cả tên và số dư để chọn đúng ví ngay trong sheet,
 * không phải nhớ số dư từ màn hình phía sau.
 */
@Composable
private fun WalletChoiceRow(
    wallets: List<WalletAssetItem>,
    selectedId: Long?,
    enabled: Boolean,
    onSelect: (Long) -> Unit,
) {
    LazyRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(AppTheme.dimensions.spaceSmall),
        contentPadding = PaddingValues(vertical = 2.dp),
    ) {
        items(items = wallets, key = { it.wallet.id }) { item ->
            val isSelected = item.wallet.id == selectedId
            FilterChip(
                selected = isSelected,
                onClick = { onSelect(item.wallet.id) },
                enabled = enabled,
                label = {
                    Column {
                        Text(
                            text = item.wallet.name,
                            style = AppTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = CurrencyConverter.formatForeignAmount(
                                amountCents = item.balance.amountInCents,
                                currencyCode = item.wallet.currencyCode,
                            ),
                            style = AppTheme.typography.labelMedium,
                            color = if (isSelected) AppTheme.colors.onInkMuted else AppTheme.colors.textMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                shape = AppTheme.shapes.capsule,
                modifier = Modifier.defaultMinSize(minHeight = AppTheme.dimensions.minTouchTarget),
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = AppTheme.colors.ink,
                    selectedLabelColor = AppTheme.colors.onInk,
                    containerColor = AppTheme.colors.surfaceSunken,
                    labelColor = AppTheme.colors.textSecondary,
                    disabledContainerColor = AppTheme.colors.surfaceSunken,
                    disabledLabelColor = AppTheme.colors.textMuted,
                ),
                border = FilterChipDefaults.filterChipBorder(
                    borderColor = AppTheme.colors.separator,
                    selectedBorderColor = AppTheme.colors.ink,
                    enabled = enabled,
                    selected = isSelected,
                ),
            )
        }
    }
}
