package com.notepay.feature.billsplit.main

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ReceiptLong
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.notepay.R
import com.notepay.core.designsystem.component.dialog.ConfirmDeleteDialog
import com.notepay.core.designsystem.component.effect.AppAtmosphericBackground
import com.notepay.core.designsystem.component.feedback.EmptyStateWithAction
import com.notepay.core.designsystem.component.surface.AppSurfaceCard
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.core.designsystem.formatter.MoneyFormatter
import com.notepay.core.designsystem.theme.AppTheme
import com.notepay.core.designsystem.util.VietQrCardData
import com.notepay.core.designsystem.util.VietQrCardRenderer
import com.notepay.core.designsystem.util.VietQrGenerator
import com.notepay.core.navigation.NotePayAnimatedContent
import com.notepay.core.navigation.NotePayStaggeredEntrance
import com.notepay.domain.money.Money
import com.notepay.feature.billsplit.main.sheet.BillSplitCreateSheet
import com.notepay.feature.billsplit.main.sheet.VietQrConfigFullScreenDialog
import java.util.UUID
import kotlinx.coroutines.launch

/** Clearance below list items for the regular-width floating action. */
private val FabClearance = 104.dp

/**
 * The actual bill-list frame owns the create action's placement. At compact
 * widths or larger system fonts it reserves a footer instead of overlaying
 * the list's actionable debtor cards. Regular widths keep the floating CTA.
 */
@Composable
internal fun BillSplitActionFrame(
    showCreate: Boolean,
    createLabel: String,
    onCreate: () -> Unit,
    header: @Composable () -> Unit,
    content: @Composable ColumnScope.(Dp) -> Unit,
) {
    val stacked = useAdaptiveBillSplitActions()
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val bottomPadding = if (showCreate && stacked) 16.dp else navBottom + FabClearance
    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            header()
            content(bottomPadding)
            if (showCreate && stacked) {
                BillSplitCreateAction(
                    label = createLabel,
                    onClick = onCreate,
                    stacked = true,
                    modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp),
                )
            }
        }
        if (showCreate && !stacked) {
            BillSplitCreateAction(
                label = createLabel,
                onClick = onCreate,
                stacked = false,
                modifier = Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(16.dp),
            )
        }
    }
}

@Composable
private fun BillSplitCreateAction(
    label: String,
    onClick: () -> Unit,
    stacked: Boolean,
    modifier: Modifier,
) {
    if (stacked) {
        AppSurfaceCard(
            modifier = modifier,
            onClick = onClick,
            shape = AppTheme.shapes.capsule,
            containerColor = AppTheme.colors.ink,
            contentColor = AppTheme.colors.onInk,
            border = null,
            elevated = true,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 56.dp)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                Icon(Icons.Rounded.Add, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(
                    text = label,
                    modifier = Modifier.weight(1f, fill = false),
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    } else {
        ExtendedFloatingActionButton(
            onClick = onClick,
            icon = { Icon(Icons.Rounded.Add, contentDescription = null) },
            text = {
                Text(
                    text = label,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            shape = AppTheme.shapes.capsule,
            containerColor = AppTheme.colors.ink,
            contentColor = AppTheme.colors.onInk,
            elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 4.dp),
            modifier = modifier,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BillSplitScreen(
    onDebtorClick: (String) -> Unit,
    onFeedback: suspend (UiFeedback) -> Boolean,
    onBack: () -> Unit = {},
    onAddExpense: () -> Unit = {},
    initialShowCreate: Boolean = false,
    initialTransactionId: Long? = null,
    onClearShowCreate: () -> Unit = {},
    viewModel: BillSplitViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    LaunchedEffect(viewModel, onFeedback) {
        viewModel.feedback.collect { feedback ->
            launch { onFeedback(feedback) }
        }
    }

    var createDraftId by rememberSaveable { mutableStateOf<String?>(null) }
    var createDialogTransactionId by rememberSaveable { mutableStateOf<Long?>(null) }
    var showPaidHistory by rememberSaveable { mutableStateOf(false) }
    var qrConfigWalletId by remember { mutableStateOf<Long?>(null) }
    var pendingDeleteBill by remember { mutableStateOf<BillSplitItemState?>(null) }

    fun openCreateDraft(transactionId: Long? = null) {
        if (createDraftId == null) {
            createDialogTransactionId = transactionId
            createDraftId = UUID.randomUUID().toString()
        }
    }

    fun closeCreateDraft() {
        createDraftId = null
        createDialogTransactionId = null
    }

    BackHandler(enabled = showPaidHistory) {
        showPaidHistory = false
    }

    LaunchedEffect(initialShowCreate, initialTransactionId) {
        if (initialShowCreate) {
            openCreateDraft(initialTransactionId)
            onClearShowCreate()
        }
    }

    val qrConfigWallet = qrConfigWalletId?.let { id ->
        state.wallets.find { it.id == id }
    }

    val title = stringResource(R.string.bill_split_title)
    val historyTitle = stringResource(R.string.billsplit_tab_paid)
    val emptyAll = stringResource(R.string.bill_split_empty)
    val emptyUnpaid = stringResource(R.string.bill_split_empty_unpaid)
    val emptyPaid = stringResource(R.string.bill_split_empty_paid)
    val createCta = stringResource(R.string.billsplit_create_cta)
    val confirmDeleteTitle = stringResource(R.string.confirm_delete_bill_title)
    val confirmDeleteMessageFormat = stringResource(R.string.dialog_delete_confirm_format)
    val linkedBankLabel = stringResource(R.string.bank_linked)
    val sharePaymentRequestTitle = stringResource(R.string.billsplit_share_qr_image)
    val shareQrFailedMsg = stringResource(R.string.billsplit_share_qr_failed)
    val qrMissingMsg = stringResource(R.string.bill_split_vietqr_missing)
    val setupQrShortLabel = stringResource(R.string.billsplit_setup_vietqr_short)

    val activeWallet = state.activeWallet
    val activeBank = remember(activeWallet?.bankBin, state.banks) {
        state.banks.find { it.bin == activeWallet?.bankBin }
    }
    val hasActiveQr = activeWallet?.bankBin != null && !activeWallet.accountNumber.isNullOrBlank()
    val receiveAccountLabel = remember(activeWallet, activeBank) {
        activeWallet?.takeIf { !it.bankBin.isNullOrBlank() && !it.accountNumber.isNullOrBlank() }?.let { wallet ->
            val bankShort = activeBank?.shortName ?: wallet.bankBin
            val last4 = wallet.accountNumber?.takeLast(4)?.let { "\u2022\u2022$it" }
            listOfNotNull(bankShort, last4).joinToString(" ").ifBlank { wallet.name }
        }
    }

    val unpaidGroups = remember(state.unpaidSplits) {
        state.unpaidSplits.groupBy { it.split.debtorName }.entries.toList()
    }

    Box(modifier = Modifier.fillMaxSize()) {
        AppAtmosphericBackground(
            modifier = Modifier.matchParentSize(),
            forceSoftBlurOnPhoto = true,
        )

        BillSplitActionFrame(
            showCreate = !showPaidHistory && unpaidGroups.isNotEmpty(),
            createLabel = createCta,
            onCreate = { openCreateDraft() },
            header = {
                BillSplitHeader(
                    title = if (showPaidHistory) historyTitle else title,
                    showPaidHistory = showPaidHistory,
                    onBackClick = {
                        if (showPaidHistory) showPaidHistory = false else onBack()
                    },
                    onToggleHistory = { showPaidHistory = !showPaidHistory },
                )
            },
        ) { bottomPadding ->
            NotePayAnimatedContent(
                targetState = showPaidHistory,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                label = "billsplit-mode",
            ) { showingHistory ->
                if (showingHistory) {
                    PaidHistoryContent(
                        paidSplits = state.paidSplits,
                        emptyTitle = emptyPaid,
                        bottomPadding = bottomPadding,
                        onDebtorClick = onDebtorClick,
                        onDelete = { pendingDeleteBill = it },
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    val emptyTitle = if (state.paidSplits.isEmpty()) emptyAll else emptyUnpaid
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(
                            start = 16.dp,
                            top = 8.dp,
                            end = 16.dp,
                            bottom = bottomPadding,
                        ),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        item {
                            NotePayStaggeredEntrance(index = 0) {
                                BillSplitOverview(
                                    totalAmountCents = state.unpaidSplits.sumOf { it.split.amount.amountInCents },
                                    debtorCount = unpaidGroups.size,
                                    splitCount = state.unpaidSplits.size,
                                    hasQrConfigured = hasActiveQr,
                                    receiveAccountLabel = receiveAccountLabel,
                                    onChangeReceiveAccount = (activeWallet ?: state.wallets.firstOrNull())
                                        ?.let { wallet -> { qrConfigWalletId = wallet.id } },
                                )
                            }
                        }

                        if (unpaidGroups.isEmpty()) {
                            item {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 24.dp, bottom = 16.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    EmptyStateWithAction(
                                        title = emptyTitle,
                                        icon = Icons.AutoMirrored.Outlined.ReceiptLong,
                                        actionLabel = createCta,
                                        onClick = { openCreateDraft() },
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                        } else {
                            items(unpaidGroups, key = { it.key }) { (debtorName, splits) ->
                                val totalAmountCents = splits.sumOf { it.split.amount.amountInCents }
                                val amountStr = MoneyFormatter.format(Money(totalAmountCents))
                                val qrBankBin = activeWallet?.bankBin
                                val qrAccountNumber = activeWallet?.accountNumber
                                val qrMemoCode = "NP " + debtorName
                                    .filter { it.isLetterOrDigit() || it.isWhitespace() }
                                    .trim()
                                    .uppercase()

                                DebtorGroupRow(
                                    debtorName = debtorName,
                                    totalAmountCents = totalAmountCents,
                                    splitCount = splits.size,
                                    hasQrConfigured = !qrBankBin.isNullOrBlank() && !qrAccountNumber.isNullOrBlank(),
                                    onClick = { onDebtorClick(debtorName) },
                                    onShare = {
                                        if (!qrBankBin.isNullOrBlank() && !qrAccountNumber.isNullOrBlank()) {
                                            val emv = VietQrGenerator.generateEmvCoPayload(
                                                bankBin = qrBankBin,
                                                accountNumber = qrAccountNumber,
                                                amountCents = totalAmountCents,
                                                memo = qrMemoCode,
                                                accountName = activeWallet.accountName,
                                            )
                                            val cardData = VietQrCardData(
                                                emvPayload = emv,
                                                bankShortName = activeBank?.shortName ?: linkedBankLabel,
                                                bankFullName = activeBank?.name ?: linkedBankLabel,
                                                bankLogoUrl = activeBank?.logoUrl,
                                                accountName = activeWallet.accountName.orEmpty(),
                                                accountNumber = qrAccountNumber,
                                                amountFormatted = amountStr,
                                                memo = qrMemoCode,
                                            )
                                            coroutineScope.launch {
                                                VietQrCardRenderer.shareVietQrCardImage(
                                                    context = context,
                                                    data = cardData,
                                                    chooserTitle = sharePaymentRequestTitle,
                                                    filePrefix = "billsplit_$debtorName",
                                                ).onFailure {
                                                    onFeedback(UiFeedback(shareQrFailedMsg, type = FeedbackType.Error))
                                                }
                                            }
                                        } else {
                                            val targetWalletId = activeWallet?.id ?: state.wallets.firstOrNull()?.id
                                            coroutineScope.launch {
                                                onFeedback(
                                                    UiFeedback(
                                                        message = qrMissingMsg,
                                                        type = FeedbackType.Warning,
                                                        actionLabel = setupQrShortLabel,
                                                        onAction = { targetWalletId?.let { qrConfigWalletId = it } },
                                                    ),
                                                )
                                            }
                                        }
                                    },
                                )
                            }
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
            onSave = { bin, accountNumber, accountName ->
                viewModel.updateWalletForQr(wallet.id, bin, accountNumber, accountName)
                qrConfigWalletId = null
            },
        )
    }

    createDraftId?.let { draftId ->
        val submission by viewModel.createSubmission.collectAsStateWithLifecycle()
        val status = submission?.takeIf { it.requestId == draftId }?.status
        val createdFeedback = stringResource(R.string.feedback_bill_split_created)
        LaunchedEffect(draftId, status) {
            if (status == BillSplitCreateStatus.Saved) {
                closeCreateDraft()
                coroutineScope.launch { onFeedback(UiFeedback(createdFeedback, type = FeedbackType.Success)) }
            }
        }
        val allDebtorNames = remember(state.unpaidSplits, state.paidSplits) {
            (state.unpaidSplits.map { it.split.debtorName } +
                state.paidSplits.map { it.split.debtorName })
                .distinct()
                .filter { it.isNotBlank() }
                .sorted()
        }
        BillSplitCreateSheet(
            recentTransactions = state.recentTransactions,
            allDebtorNames = allDebtorNames,
            initialTransactionId = createDialogTransactionId,
            isSaving = status == BillSplitCreateStatus.Saving || status == BillSplitCreateStatus.Saved,
            saveError = when (status) {
                BillSplitCreateStatus.Failed -> R.string.feedback_bill_split_create_failed
                BillSplitCreateStatus.ChangedAfterSave -> R.string.feedback_bill_split_create_conflict
                else -> null
            },
            onAddExpense = {
                closeCreateDraft()
                onAddExpense()
            },
            onConfirm = { parentTransactionId, entries ->
                viewModel.createBillSplits(draftId, parentTransactionId, entries)
            },
            onDismiss = ::closeCreateDraft,
        )
    }

    pendingDeleteBill?.let { item ->
        ConfirmDeleteDialog(
            title = confirmDeleteTitle,
            itemName = "${item.split.debtorName} • ${MoneyFormatter.format(item.split.amount)}",
            message = confirmDeleteMessageFormat.format(item.split.debtorName),
            onConfirm = {
                viewModel.deleteBillSplit(item.split.id)
                pendingDeleteBill = null
            },
            onDismiss = { pendingDeleteBill = null },
        )
    }
}

