package com.notepay.feature.billsplit.main.detail

import com.notepay.core.designsystem.theme.AppTheme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.notepay.R
import com.notepay.core.designsystem.component.button.PrimaryActionButton
import com.notepay.core.designsystem.component.dialog.ConfirmDeleteDialog
import com.notepay.core.designsystem.component.effect.AppAtmosphericBackground
import com.notepay.core.designsystem.component.effect.iosCardShadow
import com.notepay.core.designsystem.component.qr.BrandedVietQrCard
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.core.designsystem.formatter.MoneyFormatter
import com.notepay.core.designsystem.util.VietQrCardData
import com.notepay.core.designsystem.util.VietQrCardRenderer
import com.notepay.core.designsystem.util.VietQrGenerator
import com.notepay.domain.money.Money
import com.notepay.feature.billsplit.main.BillSplitViewModel
import com.notepay.feature.billsplit.main.useAdaptiveBillSplitActions
import com.notepay.feature.billsplit.main.sheet.PaymentReconciliationSheet
import com.notepay.feature.billsplit.main.sheet.isLocalForReconciliation
import com.notepay.feature.billsplit.main.sheet.VietQrConfigFullScreenDialog
import kotlinx.coroutines.launch

/**
 * At compact widths and large system text, keep the actual payment button
 * outside the weighted history viewport. Regular layouts keep the old
 * bottom-aligned footer and clearance.
 */
@Composable
internal fun DebtorHistoryActionFrame(
    showPayment: Boolean,
    onPayment: () -> Unit,
    header: @Composable () -> Unit,
    content: @Composable ColumnScope.(Dp) -> Unit,
) {
    val stacked = useAdaptiveBillSplitActions()
    val bottomPadding = when {
        showPayment && stacked -> 16.dp
        showPayment -> 104.dp
        else -> 32.dp
    }
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            header()
            content(bottomPadding)
            if (showPayment && stacked) {
                DebtorPaymentFooter(onPayment, Modifier.fillMaxWidth())
            }
        }
        if (showPayment && !stacked) {
            DebtorPaymentFooter(onPayment, Modifier.align(Alignment.BottomCenter).fillMaxWidth())
        }
    }
}

@Composable
private fun DebtorPaymentFooter(onPayment: () -> Unit, modifier: Modifier) {
    Surface(
        color = AppTheme.colors.surface.copy(alpha = 0.96f),
        border = BorderStroke(0.5.dp, AppTheme.colors.hairline),
        modifier = modifier,
    ) {
        PrimaryActionButton(
            text = stringResource(R.string.action_confirm_payment),
            leadingIcon = Icons.Rounded.Payments,
            onClick = onPayment,
            modifier = Modifier.navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun DebtorDetailScreen(
    debtorName: String,
    onBack: () -> Unit,
    onFeedback: suspend (UiFeedback) -> Boolean,
    onSettled: (UiFeedback) -> Unit = { onBack() },
    viewModel: BillSplitViewModel = hiltViewModel()
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val coroutineScope = rememberCoroutineScope()

    LaunchedEffect(viewModel, onFeedback) {
        viewModel.feedback.collect { feedback ->
            launch { onFeedback(feedback) }
        }
    }

    LaunchedEffect(viewModel, onSettled) {
        viewModel.settledFeedback.collect { feedback ->
            onSettled(feedback)
        }
    }

    val unpaidDebtorSplits by remember(state.unpaidSplits, debtorName) {
        derivedStateOf {
            state.unpaidSplits.filter { it.split.debtorName.equals(debtorName, ignoreCase = true) }
        }
    }

    val paidDebtorSplits by remember(state.paidSplits, debtorName) {
        derivedStateOf {
            state.paidSplits.filter { it.split.debtorName.equals(debtorName, ignoreCase = true) }
        }
    }

    val allDebtorSplits by remember(unpaidDebtorSplits, paidDebtorSplits) {
        derivedStateOf {
            (unpaidDebtorSplits + paidDebtorSplits).sortedByDescending { it.split.createdAt }
        }
    }

    val totalAmountCents by remember(unpaidDebtorSplits) {
        derivedStateOf {
            unpaidDebtorSplits.sumOf { it.split.amount.amountInCents }
        }
    }

    val activeWallet = state.activeWallet
    val context = LocalContext.current
    val linkedBankName = stringResource(R.string.bank_linked)
    val shareQrChooserTitle = stringResource(R.string.billsplit_share_qr_image)
    val shareQrFailedMsg = stringResource(R.string.billsplit_share_qr_failed)
    var qrConfigWalletId by remember { mutableStateOf<Long?>(null) }
    var pendingDeleteSplitId by remember { mutableStateOf<Long?>(null) }
    var showReconciliationSheet by remember { mutableStateOf(false) }

    val qrConfigWallet = qrConfigWalletId?.let { id ->
        state.wallets.find { it.id == id }
    }

    val matchedBank = remember(activeWallet, state.banks) {
        state.banks.find { it.bin == activeWallet?.bankBin }
    }
    val bankName = matchedBank?.shortName ?: linkedBankName

    val memoCode = remember(debtorName) {
        val sanitized = debtorName.filter { it.isLetterOrDigit() || it.isWhitespace() }.trim().uppercase()
        "NP $sanitized"
    }

    val emvPayload = remember(activeWallet, totalAmountCents, memoCode) {
        if (activeWallet?.bankBin != null && activeWallet.accountNumber != null) {
            VietQrGenerator.generateEmvCoPayload(
                bankBin = activeWallet.bankBin,
                accountNumber = activeWallet.accountNumber,
                amountCents = totalAmountCents,
                memo = memoCode,
                accountName = activeWallet.accountName,
            )
        } else null
    }

    val qrCardData = remember(emvPayload, matchedBank, bankName, activeWallet, totalAmountCents, memoCode) {
        if (emvPayload != null && activeWallet != null && totalAmountCents > 0L) {
            VietQrCardData(
                emvPayload = emvPayload,
                bankShortName = bankName,
                bankFullName = matchedBank?.name ?: bankName,
                bankLogoUrl = matchedBank?.logoUrl,
                accountName = activeWallet.accountName.orEmpty(),
                accountNumber = activeWallet.accountNumber.orEmpty(),
                amountFormatted = MoneyFormatter.format(Money(totalAmountCents)),
                memo = memoCode,
            )
        } else null
    }

    val shareQrImage: () -> Unit = {
        qrCardData?.let { data ->
            coroutineScope.launch {
                VietQrCardRenderer.shareVietQrCardImage(
                    context = context,
                    data = data,
                    chooserTitle = shareQrChooserTitle,
                    filePrefix = "qr_$debtorName",
                ).onFailure {
                    onFeedback(UiFeedback(shareQrFailedMsg, type = FeedbackType.Error))
                }
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        AppAtmosphericBackground(
            modifier = Modifier.matchParentSize(),
            forceSoftBlurOnPhoto = true,
        )

        DebtorHistoryActionFrame(
            showPayment = unpaidDebtorSplits.isNotEmpty(),
            onPayment = { showReconciliationSheet = true },
            header = {
                DebtorDetailHeader(
                    title = stringResource(R.string.debtor_detail_title, debtorName),
                    canShareQr = qrCardData != null,
                    onBack = onBack,
                    onShareQr = shareQrImage,
                )
            },
        ) { bottomPadding ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                if (state.isLoading) {
                    Box(Modifier.fillMaxSize(), Alignment.Center) {
                        CircularProgressIndicator(color = AppTheme.colors.primary)
                    }
                } else if (allDebtorSplits.isEmpty()) {
                    Box(Modifier.fillMaxSize(), Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                            Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = AppTheme.colors.primary, modifier = Modifier.size(64.dp))
                            Spacer(Modifier.height(16.dp))
                            Text(stringResource(R.string.debtor_no_history), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(16.dp))
                            Button(
                                onClick = onBack,
                                shape = AppTheme.shapes.capsule,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = AppTheme.colors.ink,
                                    contentColor = AppTheme.colors.onInk,
                                ),
                            ) { Text(stringResource(R.string.action_back)) }
                        }
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(
                            start = 16.dp,
                            top = 8.dp,
                            end = 16.dp,
                            bottom = bottomPadding,
                        ),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        item {
                            DebtorSplitSummaryCard(
                                debtorName = debtorName,
                                outstandingAmount = Money(totalAmountCents),
                                unpaidCount = unpaidDebtorSplits.size,
                            )
                        }

                        item {
                            if (qrCardData != null && activeWallet != null && totalAmountCents > 0L) {
                                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    BrandedVietQrCard(data = qrCardData)

                                    Button(
                                        onClick = shareQrImage,
                                        shape = AppTheme.shapes.capsule,
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = AppTheme.colors.ink,
                                            contentColor = AppTheme.colors.onInk,
                                        ),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .defaultMinSize(minHeight = 48.dp),
                                    ) {
                                        Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(8.dp))
                                        Text(shareQrChooserTitle, fontWeight = FontWeight.Bold)
                                    }

                                    TransferDetailsCopyCard(
                                        bankName = bankName,
                                        accountNumber = activeWallet.accountNumber.orEmpty(),
                                        accountName = activeWallet.accountName.orEmpty(),
                                        amountStr = MoneyFormatter.format(Money(totalAmountCents)),
                                        amountRaw = (totalAmountCents / 100).toString(),
                                        memoCode = memoCode,
                                        onFeedback = { feedback ->
                                            coroutineScope.launch { onFeedback(feedback) }
                                        },
                                    )
                                }
                            } else {
                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .iosCardShadow(shape = AppTheme.shapes.corner20, elevated = false),
                                    shape = AppTheme.shapes.corner20,
                                    color = AppTheme.colors.surface,
                                    border = BorderStroke(0.5.dp, AppTheme.colors.hairline),
                                ) {
                                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Icon(Icons.Rounded.Info, contentDescription = null, tint = AppTheme.colors.warning)
                                            Text(stringResource(R.string.bill_split_vietqr_missing), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                        }
                                        Text(
                                            text = stringResource(R.string.bill_split_vietqr_prompt_format, activeWallet?.name ?: stringResource(R.string.wallet_default)),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = AppTheme.colors.textSecondary,
                                        )
                                        Button(
                                            onClick = { qrConfigWalletId = (activeWallet ?: state.wallets.firstOrNull())?.id },
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .defaultMinSize(minHeight = 48.dp),
                                            shape = AppTheme.shapes.capsule,
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = AppTheme.colors.ink,
                                                contentColor = AppTheme.colors.onInk,
                                            ),
                                        ) {
                                            Icon(Icons.Rounded.QrCode2, contentDescription = null)
                                            Spacer(Modifier.width(8.dp))
                                            Text(stringResource(R.string.action_configure_vietqr), fontWeight = FontWeight.Bold)
                                        }
                                    }
                                }
                            }
                        }

                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = stringResource(R.string.debt_reconciliation_history),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    text = stringResource(
                                        R.string.debt_reconciliation_summary_format,
                                        unpaidDebtorSplits.size,
                                        paidDebtorSplits.size,
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = AppTheme.colors.textSecondary,
                                )
                            }
                        }

                        items(allDebtorSplits, key = { it.split.id }) { item ->
                            DebtorHistoryItemCard(
                                item = item,
                                onDelete = {
                                    if (item.split.reconciliationTxId == null) {
                                        pendingDeleteSplitId = item.split.id
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    qrConfigWallet?.let { wallet ->
        VietQrConfigFullScreenDialog(
            wallet = wallet,
            banks = state.banks,
            onDismiss = { qrConfigWalletId = null },
            onSave = { bin, accNum, accName ->
                viewModel.updateWalletForQr(wallet.id, bin, accNum, accName)
                qrConfigWalletId = null
            }
        )
    }

    val pendingDeleteItem = allDebtorSplits.firstOrNull { item ->
        item.split.id == pendingDeleteSplitId && item.split.reconciliationTxId == null
    }
    LaunchedEffect(pendingDeleteSplitId, pendingDeleteItem?.split?.id) {
        if (pendingDeleteSplitId != null && pendingDeleteItem == null) {
            pendingDeleteSplitId = null
        }
    }

    pendingDeleteItem?.let { item ->
        val note = item.parentTransaction?.note ?: stringResource(R.string.debt_transaction_fallback)
        ConfirmDeleteDialog(
            title = stringResource(R.string.confirm_delete_bill_title),
            itemName = "$note • ${MoneyFormatter.format(item.split.amount)}",
            onConfirm = {
                if (pendingDeleteSplitId == item.split.id) {
                    pendingDeleteSplitId = null
                    // The repository repeats this check inside its delete transaction.
                    val stillDeletable = allDebtorSplits.any { current ->
                        current.split.id == item.split.id && current.split.reconciliationTxId == null
                    }
                    if (stillDeletable) viewModel.deleteBillSplit(item.split.id)
                }
            },
            onDismiss = {
                if (pendingDeleteSplitId == item.split.id) pendingDeleteSplitId = null
            },
        )
    }

    if (showReconciliationSheet) {
        PaymentReconciliationSheet(
            debtorName = debtorName, totalDebt = Money(totalAmountCents),
            recentTransactions = state.recentTransactions, wallets = state.wallets,
            allowTransferReconciliation = unpaidDebtorSplits.all { item ->
                item.parentTransaction?.let { tx ->
                    tx.type == com.notepay.domain.model.TransactionType.EXPENSE && !tx.isInternalTransfer &&
                        tx.isLocalForReconciliation(item.wallet)
                } == true
            },
            onDismiss = { showReconciliationSheet = false },
            onConfirm = { incomeTxId ->
                showReconciliationSheet = false
                viewModel.markDebtorAsPaidWithReconciliation(
                    debtorName = debtorName,
                    splitIds = unpaidDebtorSplits.map { it.split.id },
                    incomeTxId = incomeTxId
                )
            }
        )
    }
}

@Composable
internal fun DebtorDetailHeader(
    title: String,
    canShareQr: Boolean,
    onBack: () -> Unit,
    onShareQr: () -> Unit,
) {
    val pillColor = AppTheme.colors.surface.copy(alpha = if (AppTheme.colors.isLight) 0.92f else 0.88f)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Surface(
            onClick = onBack,
            shape = CircleShape,
            color = pillColor,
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
                )
            }
        }

        Text(
            text = title,
            style = AppTheme.typography.displaySerif,
            color = AppTheme.colors.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .semantics { heading() },
        )

        if (canShareQr) {
            Surface(
                onClick = onShareQr,
                shape = CircleShape,
                color = pillColor,
                border = BorderStroke(0.5.dp, AppTheme.colors.hairline),
                modifier = Modifier
                    .size(48.dp)
                    .iosCardShadow(shape = CircleShape, elevated = false),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.Share,
                        contentDescription = stringResource(R.string.billsplit_share_qr_image),
                        tint = AppTheme.colors.primary,
                    )
                }
            }
        }
    }
}

