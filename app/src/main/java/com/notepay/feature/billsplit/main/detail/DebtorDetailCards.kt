package com.notepay.feature.billsplit.main.detail

import android.content.ClipData
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Payments
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.notepay.R
import com.notepay.core.designsystem.component.surface.AppSurfaceCard
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.core.designsystem.formatter.MoneyFormatter
import com.notepay.core.designsystem.formatter.PresentationDateFormatter
import com.notepay.core.designsystem.theme.AppTheme
import com.notepay.core.designsystem.theme.HomeHeroCardDarkBottom
import com.notepay.core.designsystem.theme.HomeHeroCardDarkRim
import com.notepay.core.designsystem.theme.HomeHeroCardDarkTop
import com.notepay.core.designsystem.theme.HomeHeroCardLightBottom
import com.notepay.core.designsystem.theme.HomeHeroCardLightRim
import com.notepay.core.designsystem.theme.HomeHeroCardLightTop
import com.notepay.domain.model.Category
import com.notepay.domain.money.Money
import com.notepay.feature.billsplit.main.BillSplitItemState
import com.notepay.feature.billsplit.main.useAdaptiveBillSplitActions
import com.notepay.feature.category.mapper.CategoryAvatar
import java.util.Locale
import kotlinx.coroutines.launch

@Composable
internal fun DebtorHistoryItemCard(
    item: BillSplitItemState,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val parentTx = item.parentTransaction
    val note = parentTx?.note ?: stringResource(R.string.debt_transaction_fallback)
    val isPaid = item.split.isPaid
    val shape = AppTheme.shapes.corner16
    val category = parentTx?.category ?: Category.OTHER
    val amount = MoneyFormatter.format(item.split.amount)
    val createdDate = PresentationDateFormatter.formatDate(item.split.createdAt)
    val dateSubtext = if (isPaid) {
        val paidDate = PresentationDateFormatter.formatDate(item.split.paidAt)
        stringResource(R.string.debt_dates_paid_format, createdDate, paidDate)
    } else {
        stringResource(R.string.debt_dates_pending_format, createdDate)
    }
    val canDelete = item.split.reconciliationTxId == null
    val stacked = useAdaptiveBillSplitActions()

    AppSurfaceCard(
        modifier = modifier.fillMaxWidth(),
        containerColor = AppTheme.colors.surface,
        shape = shape,
        useShadow = true,
    ) {
        if (stacked) {
            // Full-width financial text and an independent action avoid the
            // zero-width note / clipped amount seen at large system text size.
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CategoryAvatar(category = category)
                    DebtorHistoryNote(note, stacked = true, modifier = Modifier.weight(1f))
                }
                DebtorHistoryBadge(isPaid)
                DebtorHistoryDate(dateSubtext)
                DebtorHistoryAmount(amount, isPaid, modifier = Modifier.fillMaxWidth())
                if (canDelete) {
                    DebtorHistoryDelete(note, amount, onDelete, Modifier.align(Alignment.End))
                }
            }
        } else {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                CategoryAvatar(category = category)
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        DebtorHistoryNote(note, stacked = false, modifier = Modifier.weight(1f, fill = false))
                        Spacer(Modifier.width(8.dp))
                        DebtorHistoryBadge(isPaid)
                    }
                    DebtorHistoryDate(dateSubtext)
                }
                Column(horizontalAlignment = Alignment.End) {
                    DebtorHistoryAmount(amount, isPaid)
                    if (canDelete) DebtorHistoryDelete(note, amount, onDelete)
                }
            }
        }
        if (!canDelete) {
            Text(
                text = stringResource(R.string.feedback_reconciliation_locked),
                style = MaterialTheme.typography.bodySmall,
                color = AppTheme.colors.textSecondary,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
            )
        }
    }
}

@Composable
private fun DebtorHistoryNote(note: String, stacked: Boolean, modifier: Modifier) {
    Text(
        text = note,
        style = MaterialTheme.typography.bodyLarge,
        fontWeight = FontWeight.SemiBold,
        color = AppTheme.colors.textPrimary,
        maxLines = if (stacked) Int.MAX_VALUE else 2,
        overflow = if (stacked) TextOverflow.Clip else TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

@Composable
private fun DebtorHistoryBadge(isPaid: Boolean) {
    val badgeFg = if (isPaid) AppTheme.colors.success else AppTheme.colors.warning
    val badgeBg = badgeFg.copy(alpha = 0.14f)
    Surface(shape = AppTheme.shapes.corner12, color = badgeBg) {
        Text(
            text = stringResource(if (isPaid) R.string.debt_paid else R.string.debt_pending_collection),
            style = MaterialTheme.typography.labelSmall,
            color = badgeFg,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun DebtorHistoryDate(dateSubtext: String) {
    Text(text = dateSubtext, style = MaterialTheme.typography.bodySmall, color = AppTheme.colors.textSecondary)
}

@Composable
private fun DebtorHistoryAmount(amount: String, isPaid: Boolean, modifier: Modifier = Modifier) {
    Text(
        text = amount,
        style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
        fontWeight = FontWeight.Bold,
        color = if (isPaid) AppTheme.colors.success else AppTheme.colors.warning,
        modifier = modifier,
    )
}

@Composable
private fun DebtorHistoryDelete(note: String, amount: String, onDelete: () -> Unit, modifier: Modifier = Modifier) {
    IconButton(
        onClick = onDelete,
        modifier = modifier.size(AppTheme.dimensions.minTouchTarget),
    ) {
        Icon(
            imageVector = Icons.Rounded.DeleteOutline,
            contentDescription = stringResource(R.string.billsplit_history_delete_format, note, amount),
            tint = MaterialTheme.colorScheme.error,
        )
    }
}

@Composable
internal fun DebtorSplitSummaryCard(
    debtorName: String,
    outstandingAmount: Money,
    unpaidCount: Int,
    modifier: Modifier = Modifier,
) {
    val isSettled = outstandingAmount.amountInCents <= 0L
    val accent = if (isSettled) AppTheme.colors.success else AppTheme.colors.warning
    val isLight = AppTheme.colors.isLight
    val shape = AppTheme.shapes.corner24
    val heroGradient = remember(isLight) {
        val top = if (isLight) HomeHeroCardLightTop else HomeHeroCardDarkTop
        val bottom = if (isLight) HomeHeroCardLightBottom else HomeHeroCardDarkBottom
        Brush.verticalGradient(listOf(top, bottom))
    }
    val rimColor = if (isLight) HomeHeroCardLightRim else HomeHeroCardDarkRim

    AppSurfaceCard(
        modifier = modifier.fillMaxWidth(),
        shape = shape,
        containerColor = Color.Transparent,
        border = BorderStroke(1.dp, rimColor),
        elevated = true,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(heroGradient)
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(AppTheme.shapes.corner12)
                        .background(accent.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (isSettled) Icons.Rounded.CheckCircle else Icons.Rounded.Payments,
                        contentDescription = null,
                        tint = accent,
                    )
                }
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (isSettled) {
                            stringResource(R.string.debt_settled_with_format, debtorName)
                        } else {
                            stringResource(R.string.debt_collect_from_format, debtorName)
                        },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = AppTheme.colors.textPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = if (isSettled) {
                            stringResource(R.string.debt_no_pending)
                        } else {
                            pluralStringResource(R.plurals.debt_pending_count, unpaidCount, unpaidCount)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = AppTheme.colors.textSecondary,
                    )
                }
                Surface(
                    shape = AppTheme.shapes.capsule,
                    color = accent.copy(alpha = 0.14f),
                ) {
                    Text(
                        text = if (isSettled) stringResource(R.string.debt_complete) else stringResource(R.string.debt_collect),
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = accent,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }

            Text(
                text = MoneyFormatter.format(outstandingAmount),
                style = AppTheme.typography.amountHero.copy(fontFeatureSettings = "tnum"),
                color = accent,
            )
        }
    }
}

@Composable
internal fun TransferDetailsCopyCard(
    bankName: String,
    accountNumber: String,
    accountName: String,
    amountStr: String,
    amountRaw: String,
    memoCode: String,
    onFeedback: (UiFeedback) -> Unit,
    modifier: Modifier = Modifier,
) {
    val clipboard = LocalClipboard.current
    val coroutineScope = rememberCoroutineScope()
    val copyBankMessage = stringResource(R.string.feedback_copy_bank)
    val copyAccountNumberMessage = stringResource(R.string.feedback_copy_account_number)
    val copyAccountNameMessage = stringResource(R.string.feedback_copy_account_name)
    val copyAmountMessage = stringResource(R.string.feedback_copy_amount_format, amountRaw)
    val copyMemoMessage = stringResource(R.string.feedback_copy_memo)

    fun copyToClipboard(text: String, feedbackMessage: String) {
        coroutineScope.launch {
            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("NotePay", text)))
            onFeedback(UiFeedback(feedbackMessage, type = FeedbackType.Success))
        }
    }

    AppSurfaceCard(
        modifier = modifier.fillMaxWidth(),
        shape = AppTheme.shapes.corner20,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
        useShadow = false,
        contentPadding = PaddingValues(16.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                text = stringResource(R.string.transfer_details_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

            CopyableDetailRow(
                label = stringResource(R.string.transfer_bank),
                value = bankName.uppercase(Locale.ROOT),
                onCopy = { copyToClipboard(bankName, copyBankMessage) },
            )
            CopyableDetailRow(
                label = stringResource(R.string.transfer_account_number),
                value = accountNumber,
                onCopy = { copyToClipboard(accountNumber, copyAccountNumberMessage) },
            )
            CopyableDetailRow(
                label = stringResource(R.string.transfer_account_name),
                value = accountName.uppercase(Locale.ROOT),
                onCopy = { copyToClipboard(accountName, copyAccountNameMessage) },
            )
            CopyableDetailRow(
                label = stringResource(R.string.transfer_amount),
                value = amountStr,
                valueColor = MaterialTheme.colorScheme.error,
                onCopy = { copyToClipboard(amountRaw, copyAmountMessage) },
            )
            CopyableDetailRow(
                label = stringResource(R.string.transfer_memo),
                value = memoCode,
                valueColor = MaterialTheme.colorScheme.primary,
                onCopy = { copyToClipboard(memoCode, copyMemoMessage) },
            )
        }
    }
}

@Composable
private fun CopyableDetailRow(
    label: String,
    value: String,
    valueColor: Color = MaterialTheme.colorScheme.onSurface,
    onCopy: () -> Unit,
) {
    val copyLabel = stringResource(R.string.copy_field_action_format, label)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = AppTheme.dimensions.minTouchTarget)
            .clickable(role = Role.Button, onClickLabel = copyLabel, onClick = onCopy)
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = value,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Bold,
                color = valueColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Box(
            modifier = Modifier.size(AppTheme.dimensions.minTouchTarget),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.ContentCopy,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.outline,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}
