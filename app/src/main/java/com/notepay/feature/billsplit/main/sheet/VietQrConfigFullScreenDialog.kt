package com.notepay.feature.billsplit.main.sheet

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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AccountBalance
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CreditCard
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import com.notepay.R
import com.notepay.domain.model.VietQrBank
import com.notepay.domain.model.Wallet
import com.notepay.core.designsystem.component.button.PrimaryActionButton
import com.notepay.core.designsystem.component.effect.FirefliesBackground
import com.notepay.core.designsystem.theme.AppTheme
import com.notepay.core.designsystem.util.VietQrGenerator
import com.notepay.core.common.util.StringUtils
import com.notepay.core.navigation.NotePayEmphasizedAccelerate
import com.notepay.core.navigation.NotePayEmphasizedDecelerate
import com.notepay.core.navigation.rememberNotePayHaptic
import com.notepay.core.navigation.rememberNotePayReducedMotion

internal const val VIETQR_ACCOUNT_NUMBER_TAG = "vietqr-account-number"

private enum class VietQrStep { SelectBank, EnterAccount }

@Composable
fun VietQrConfigFullScreenDialog(
    wallet: Wallet,
    banks: List<VietQrBank>,
    onDismiss: () -> Unit,
    onSave: (bankBin: String, accountNumber: String, accountName: String) -> Unit,
) {
    var stepName by rememberSaveable(wallet.id, wallet.bankBin) {
        mutableStateOf(
            if (wallet.bankBin.isNullOrBlank()) VietQrStep.SelectBank.name else VietQrStep.EnterAccount.name,
        )
    }
    val step = remember(stepName) {
        VietQrStep.entries.firstOrNull { it.name == stepName } ?: VietQrStep.SelectBank
    }
    var selectedBankBin by rememberSaveable(wallet.id, wallet.bankBin) {
        mutableStateOf(wallet.bankBin)
    }
    val selectedBank = remember(banks, selectedBankBin) {
        banks.find { it.bin == selectedBankBin }
    }
    var accountNumber by rememberSaveable(wallet.id, wallet.accountNumber) {
        mutableStateOf(wallet.accountNumber.orEmpty())
    }
    var accountName by rememberSaveable(wallet.id, wallet.accountName) {
        mutableStateOf(wallet.accountName.orEmpty())
    }
    var submitted by remember(wallet.id) { mutableStateOf(false) }
    val reducedMotion = rememberNotePayReducedMotion()
    val performHaptic = rememberNotePayHaptic()
    val playHaptic = { performHaptic(HapticFeedbackType.TextHandleMove) }

    // Dialog creates a separate Android window. Preserve NotePayTheme's localized resources
    // instead of falling back to the host Activity's resource configuration in that window.
    val localizedResources = LocalResources.current
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        CompositionLocalProvider(LocalResources provides localizedResources) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                FirefliesBackground(Modifier.fillMaxSize())
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .imePadding()
                        .padding(horizontal = 20.dp),
                ) {
                    VietQrDialogHeader(
                        step = step,
                        onBack = { playHaptic(); stepName = VietQrStep.SelectBank.name },
                        onDismiss = onDismiss,
                    )
                    AnimatedContent(
                        targetState = step,
                        transitionSpec = {
                            if (reducedMotion) {
                                EnterTransition.None togetherWith ExitTransition.None
                            } else if (targetState == VietQrStep.EnterAccount) {
                                (slideInHorizontally(tween(260, easing = NotePayEmphasizedDecelerate)) { it / 3 } +
                                    fadeIn(tween(220, easing = NotePayEmphasizedDecelerate)))
                                    .togetherWith(
                                        slideOutHorizontally(tween(200, easing = NotePayEmphasizedAccelerate)) { -it / 4 } +
                                            fadeOut(tween(150, easing = NotePayEmphasizedAccelerate)),
                                    )
                            } else {
                                (slideInHorizontally(tween(260, easing = NotePayEmphasizedDecelerate)) { -it / 3 } +
                                    fadeIn(tween(220, easing = NotePayEmphasizedDecelerate)))
                                    .togetherWith(
                                        slideOutHorizontally(tween(200, easing = NotePayEmphasizedAccelerate)) { it / 4 } +
                                            fadeOut(tween(150, easing = NotePayEmphasizedAccelerate)),
                                    )
                            }
                        },
                        label = "vietqr-fullscreen-flow",
                    ) { currentStep ->
                        when (currentStep) {
                            VietQrStep.SelectBank -> BankSelectionStep(
                                banks = banks,
                                selectedBank = selectedBank,
                                onBankSelected = { bank ->
                                    playHaptic()
                                    selectedBankBin = bank.bin
                                    stepName = VietQrStep.EnterAccount.name
                                },
                            )
                            VietQrStep.EnterAccount -> AccountDetailsStep(
                                walletName = wallet.name,
                                bank = selectedBank,
                                accountNumber = accountNumber,
                                onAccountNumberChange = { accountNumber = it.filter(Char::isDigit) },
                                accountName = accountName,
                                onAccountNameChange = { accountName = VietQrGenerator.formatAccountName(it) },
                                onChangeBank = { playHaptic(); stepName = VietQrStep.SelectBank.name },
                                submitted = submitted,
                                onSave = {
                                    val bank = selectedBank ?: return@AccountDetailsStep
                                    if (submitted || accountNumber.isBlank() || accountName.isBlank()) {
                                        return@AccountDetailsStep
                                    }
                                    submitted = true
                                    playHaptic()
                                    onSave(bank.bin, accountNumber, accountName)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun VietQrDialogHeader(step: VietQrStep, onBack: () -> Unit, onDismiss: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        if (step == VietQrStep.EnterAccount) {
            IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.billsplit_choose_bank_again))
            }
        } else Spacer(Modifier.width(48.dp))
        StepIndicator(step, Modifier.weight(1f))
        IconButton(onClick = onDismiss, modifier = Modifier.size(48.dp)) {
            Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.billsplit_close_config))
        }
    }
}

@Composable
private fun StepIndicator(step: VietQrStep, modifier: Modifier = Modifier) {
    val active = MaterialTheme.colorScheme.primary
    val inactive = MaterialTheme.colorScheme.outlineVariant
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        StepDot("1", stringResource(R.string.transfer_bank), true, active)
        Box(Modifier.weight(1f).height(2.dp).background(if (step == VietQrStep.EnterAccount) active else inactive))
        StepDot("2", stringResource(R.string.billsplit_account_step), step == VietQrStep.EnterAccount, active)
    }
}

@Composable
private fun StepDot(number: String, label: String, active: Boolean, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(24.dp).clip(AppTheme.shapes.circle)
                .background(if (active) color else MaterialTheme.colorScheme.surfaceContainerHighest),
            contentAlignment = Alignment.Center,
        ) {
            Text(number, style = MaterialTheme.typography.labelSmall, color = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(4.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, fontWeight = if (active) FontWeight.Bold else FontWeight.Medium)
    }
}

@Composable
private fun BankSelectionStep(banks: List<VietQrBank>, selectedBank: VietQrBank?, onBankSelected: (VietQrBank) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val normalizedQuery = remember(query) {
        StringUtils.removeVietnameseAccents(query).trim()
    }
    val filteredBanks = remember(banks, normalizedQuery) {
        if (normalizedQuery.isEmpty()) banks else banks.filter { bank ->
            StringUtils.removeVietnameseAccents(bank.shortName).contains(normalizedQuery, ignoreCase = true) ||
                    StringUtils.removeVietnameseAccents(bank.name).contains(normalizedQuery, ignoreCase = true) ||
                    StringUtils.removeVietnameseAccents(bank.code).contains(normalizedQuery, ignoreCase = true)
        }
    }
    Column(Modifier.fillMaxSize()) {
        Text(stringResource(R.string.billsplit_choose_receiving_bank), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text(stringResource(R.string.billsplit_choose_bank_to_continue), Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 12.dp),
            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
            label = { Text(stringResource(R.string.billsplit_search_bank_name_code)) },
            singleLine = true,
            shape = AppTheme.shapes.corner16,
        )
        if (filteredBanks.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.billsplit_bank_not_found_compatible), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else LazyColumn(
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 20.dp),
        ) {
            items(filteredBanks, key = { it.bin }) { bank ->
                BankOption(bank, bank.bin == selectedBank?.bin) { onBankSelected(bank) }
            }
        }
    }
}

@Composable
private fun BankOption(bank: VietQrBank, selected: Boolean, onClick: () -> Unit) {
    val isLargeFont = LocalDensity.current.fontScale >= 1.45f
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 68.dp)
            .clickable(onClick = onClick),
        shape = AppTheme.shapes.corner16,
        colors = CardDefaults.cardColors(containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = .72f) else MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(if (selected) 1.5.dp else 1.dp, if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant),
    ) {
        if (isLargeFont) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BankLogo(bank.logoUrl, Modifier.size(40.dp))
                    Spacer(Modifier.weight(1f))
                    if (selected) Icon(Icons.Rounded.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                }
                Text(
                    text = bank.shortName,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = bank.name,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                BankLogo(bank.logoUrl, Modifier.size(40.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = bank.shortName,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = bank.name,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (selected) Icon(Icons.Rounded.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

@Composable
private fun AccountDetailsStep(
    walletName: String,
    bank: VietQrBank?,
    accountNumber: String,
    onAccountNumberChange: (String) -> Unit,
    accountName: String,
    onAccountNameChange: (String) -> Unit,
    onChangeBank: () -> Unit,
    submitted: Boolean,
    onSave: () -> Unit,
) {
    val isLargeFont = LocalDensity.current.fontScale >= 1.45f
    Column(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(stringResource(R.string.billsplit_receiving_info), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.billsplit_wallet_format, walletName), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp)
                    .clickable(onClick = onChangeBank),
                shape = AppTheme.shapes.corner16,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                if (isLargeFont) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            BankLogo(bank?.logoUrl, Modifier.size(40.dp))
                            Spacer(Modifier.weight(1f))
                            Text(
                                text = stringResource(R.string.billsplit_change),
                                color = MaterialTheme.colorScheme.primary,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        Text(
                            text = bank?.shortName ?: stringResource(R.string.billsplit_no_bank_selected),
                            fontWeight = FontWeight.Bold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = bank?.name.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        BankLogo(bank?.logoUrl, Modifier.size(40.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = bank?.shortName ?: stringResource(R.string.billsplit_no_bank_selected),
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = bank?.name.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            text = stringResource(R.string.billsplit_change),
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }
            OutlinedTextField(
                value = accountNumber,
                onValueChange = onAccountNumberChange,
                modifier = Modifier.fillMaxWidth().testTag(VIETQR_ACCOUNT_NUMBER_TAG),
                label = { Text(stringResource(R.string.billsplit_account_number_label)) },
                leadingIcon = { Icon(Icons.Rounded.CreditCard, contentDescription = null) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                shape = AppTheme.shapes.corner16,
            )
            OutlinedTextField(
                value = accountName,
                onValueChange = onAccountNameChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.transfer_account_name)) },
                supportingText = { Text(stringResource(R.string.billsplit_account_name_normalized)) },
                leadingIcon = { Icon(Icons.Rounded.Person, contentDescription = null) },
                singleLine = true,
                shape = AppTheme.shapes.corner16,
            )
        }
        Spacer(Modifier.height(12.dp))
        PrimaryActionButton(
            text = stringResource(R.string.action_save),
            onClick = onSave,
            enabled = !submitted && bank != null && accountNumber.isNotBlank() && accountName.isNotBlank(),
            modifier = Modifier.padding(bottom = 12.dp),
            leadingIcon = Icons.Rounded.QrCode2,
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
        )
    }
}

@Composable
private fun BankLogo(logoUrl: String?, modifier: Modifier = Modifier) {
    if (logoUrl.isNullOrBlank()) {
        Box(modifier.clip(AppTheme.shapes.corner12).background(MaterialTheme.colorScheme.primaryContainer), contentAlignment = Alignment.Center) {
            Icon(Icons.Rounded.AccountBalance, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        }
    } else AsyncImage(model = logoUrl, contentDescription = null, modifier = modifier.clip(AppTheme.shapes.corner12))
}

