package com.notepay.feature.transaction.list

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.AccountBalanceWallet
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.FileDownload
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.notepay.R
import com.notepay.core.designsystem.component.bar.GradientTopAppBar
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.core.designsystem.formatter.MoneyFormatter
import com.notepay.core.designsystem.theme.AppTheme
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.model.Wallet
import com.notepay.domain.money.Money
import com.notepay.domain.shared.SharedWalletPermissionGuard
import com.notepay.feature.transaction.component.SwipeableTransactionItem
import kotlinx.coroutines.launch

@Composable
internal fun rememberCsvExporter(
    transactions: List<Transaction>,
    walletsMap: Map<Long, String>,
    onFeedback: suspend (UiFeedback) -> Boolean,
): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val header = stringResource(R.string.tx_export_csv_header)
    val expenseLabel = stringResource(R.string.filter_type_expense)
    val incomeLabel = stringResource(R.string.filter_type_income)
    val transferLabel = stringResource(R.string.filter_type_transfer)
    val successMessage = pluralStringResource(R.plurals.tx_export_success, transactions.size, transactions.size)
    val failedMessage = stringResource(R.string.tx_export_failed)
    val fileName = stringResource(R.string.tx_export_file_name, csvFileNameStem())

    var pendingCsv by remember { mutableStateOf<String?>(null) }

    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument(CsvMimeType),
    ) { uri ->
        val csv = pendingCsv
        pendingCsv = null
        if (uri != null && csv != null) {
            scope.launch {
                val written = writeCsvToUri(context.contentResolver, uri, csv)
                onFeedback(
                    if (written) {
                        UiFeedback(message = successMessage, type = FeedbackType.Success)
                    } else {
                        UiFeedback(message = failedMessage, type = FeedbackType.Error)
                    },
                )
            }
        }
    }

    return {
        pendingCsv = buildTransactionsCsv(
            transactions = transactions,
            walletsMap = walletsMap,
            header = header,
            typeLabels = mapOf(
                TransactionType.EXPENSE to expenseLabel,
                TransactionType.INCOME to incomeLabel,
            ),
            transferLabel = transferLabel,
        )
        launcher.launch(fileName)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TransactionTopBar(
    isCalendarView: Boolean,
    onToggleCalendar: () -> Unit,
    selectedWalletId: Long?,
    wallets: List<Wallet>,
    onBack: () -> Unit,
    onOpenWalletPicker: () -> Unit,
) {
    val selectedWalletName = if (selectedWalletId == null) {
        stringResource(R.string.filter_all_accounts)
    } else {
        wallets.firstOrNull { it.id == selectedWalletId }?.name ?: stringResource(R.string.wallet_fallback)
    }

    GradientTopAppBar(
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = stringResource(R.string.action_back),
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
        },
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = stringResource(R.string.transactions_header_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 0.5.sp,
                    color = MaterialTheme.colorScheme.onSurface,
                )

                Spacer(modifier = Modifier.width(10.dp))

                if (wallets.size > 1) {
                    Spacer(modifier = Modifier.width(6.dp))
                    WalletFilterChip(label = selectedWalletName, onClick = onOpenWalletPicker)
                }
            }
        },
        actions = {
            IconButton(onClick = onToggleCalendar) {
                Icon(
                    imageVector = if (isCalendarView) Icons.AutoMirrored.Rounded.List else Icons.Rounded.CalendarMonth,
                    contentDescription = if (isCalendarView) {
                        stringResource(R.string.cd_switch_to_list)
                    } else {
                        stringResource(R.string.cd_switch_to_calendar)
                    },
                    tint = if (isCalendarView) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                )
            }
        },
    )
}

@Composable
internal fun WalletFilterChip(label: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            .clip(AppTheme.shapes.corner12)
            .clickable(
                onClickLabel = stringResource(R.string.tx_select_wallet_sheet_title),
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = AppTheme.shapes.corner12,
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f),
            border = BorderStroke(1.dp, AppTheme.colors.hairline),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .defaultMinSize(minHeight = 40.dp)
                    .padding(horizontal = 10.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.AccountBalanceWallet,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(14.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.width(2.dp))
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowDown,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    }
}

@Composable
internal fun SummaryStatisticsCard(
    totalIncome: Money,
    totalExpense: Money,
    transactionCount: Int,
    netBalance: Money,
    modifier: Modifier = Modifier,
    onExport: (() -> Unit)? = null,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = AppTheme.shapes.corner20,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.summary_income_header),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "+${MoneyFormatter.format(totalIncome)}",
                        style = MaterialTheme.typography.titleLarge.copy(
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 20.sp,
                        ),
                        color = AppTheme.colors.success,
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    horizontalAlignment = Alignment.End,
                ) {
                    Text(
                        text = stringResource(R.string.summary_expense_header),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "-${MoneyFormatter.format(totalExpense)}",
                        style = MaterialTheme.typography.titleLarge.copy(
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 20.sp,
                        ),
                        color = AppTheme.colors.error,
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            HorizontalDivider(
                thickness = 0.5.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
            )
            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val netPrefix = if (netBalance.amountInCents >= 0) "+" else ""
                Text(
                    text = pluralStringResource(
                        R.plurals.summary_sub_format,
                        transactionCount,
                        transactionCount,
                        "$netPrefix${MoneyFormatter.format(netBalance)}",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )

                if (transactionCount > 0 && onExport != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .defaultMinSize(minHeight = 48.dp)
                            .clip(AppTheme.shapes.corner12)
                            .clickable(
                                onClickLabel = stringResource(R.string.summary_export_file),
                                onClick = onExport,
                            )
                            .padding(horizontal = 8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.FileDownload,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.summary_export_file),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun DayGroupSection(
    dayGroup: TransactionDayGroup,
    walletsMap: Map<Long, String>,
    walletsById: Map<Long, Wallet>,
    currentUserId: String?,
    selectedTransactionId: Long?,
    onTransactionClick: (Long) -> Unit,
    onEditTransaction: (Long) -> Unit,
    onDeleteTransaction: (Transaction) -> Unit,
    hapticFeedbackEnabled: Boolean = true,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = dayGroup.headerText,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val net = dayGroup.totalIncome - dayGroup.totalExpense
            val netColor = if (net.amountInCents >= 0) AppTheme.colors.success else AppTheme.colors.error
            val prefix = if (net.amountInCents >= 0) "+" else ""
            Text(
                text = "$prefix${MoneyFormatter.format(net)}",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = netColor,
            )
        }

        dayGroup.transactions.forEach { tx ->
            val wallet = walletsById[tx.walletId]
            val canEdit = !tx.isInternalTransfer &&
                (wallet == null || SharedWalletPermissionGuard.canEditTransaction(wallet, tx, currentUserId))
            val canDelete = !(tx.isInternalTransfer && tx.transferGroupId == null) &&
                (wallet == null || SharedWalletPermissionGuard.canDeleteTransaction(wallet, tx, currentUserId))
            SwipeableTransactionItem(
                transaction = tx,
                walletName = walletsMap[tx.walletId] ?: stringResource(R.string.wallet_fallback),
                onClick = { onTransactionClick(tx.id) },
                onEdit = if (canEdit) ({ onEditTransaction(tx.id) }) else null,
                onDelete = if (canDelete) ({ onDeleteTransaction(tx) }) else null,
                hapticEnabled = hapticFeedbackEnabled,
                isSelected = tx.id == selectedTransactionId,
            )
        }
    }
}
