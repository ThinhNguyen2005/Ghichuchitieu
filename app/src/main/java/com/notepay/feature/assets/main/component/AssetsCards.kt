package com.notepay.feature.assets.main.component

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.notepay.R
import com.notepay.core.designsystem.component.effect.iosCardShadow
import com.notepay.core.designsystem.formatter.MoneyFormatter
import com.notepay.core.designsystem.theme.AppTheme
import com.notepay.core.designsystem.util.CONTROL_ICON_CONTRAST
import com.notepay.core.designsystem.util.WalletUiHelper
import com.notepay.core.designsystem.util.readableOn
import com.notepay.core.designsystem.util.tintOnSurface
import com.notepay.core.navigation.rememberNotePayHaptic
import com.notepay.domain.model.CurrencyConverter
import com.notepay.domain.model.SharedWalletRole
import com.notepay.domain.model.SyncStatus
import com.notepay.domain.model.WalletType
import com.notepay.domain.shared.SharedWalletPermissionGuard
import com.notepay.feature.assets.main.WalletAssetItem
import com.notepay.feature.assets.shared.RoleBadge
import java.util.Locale
import kotlin.math.roundToInt

@Composable
internal fun WalletAssetCard(
    item: WalletAssetItem,
    onClick: () -> Unit,
    onEdit: () -> Unit,
    onSetDefault: () -> Unit,
    modifier: Modifier = Modifier,
    onPayCard: (() -> Unit)? = null,
    onAdjustBalance: (() -> Unit)? = null,
    onManageMembers: (() -> Unit)? = null,
) {
    val performHaptic = rememberNotePayHaptic()
    val wallet = item.wallet
    val colorValue = WalletUiHelper.getColor(wallet.colorKey)
    val cardSurface = AppTheme.colors.surface
    val iconFill = colorValue.tintOnSurface(cardSurface, 0.14f)
    val typeLabel = stringResource(WalletUiHelper.getWalletTypeTitleRes(wallet.type))
    val isForeign = !wallet.currencyCode.equals("VND", ignoreCase = true)
    val primaryBalanceText = if (isForeign) {
        CurrencyConverter.formatForeignAmount(item.balance.amountInCents, wallet.currencyCode)
    } else {
        MoneyFormatter.format(item.balance)
    }

    val canEdit = !wallet.isShared || SharedWalletPermissionGuard.canManageMembers(wallet)
    val canPayCard = wallet.type.isCreditCardOrLine && item.balance.amountInCents < 0L && onPayCard != null
    val canAdjustBalance = !wallet.isShared && wallet.remoteId == null && wallet.syncStatus == SyncStatus.LOCAL_ONLY &&
        (wallet.type.isInvestment || wallet.type == WalletType.SAVINGS) && onAdjustBalance != null
    val canShowMembers = wallet.isShared && onManageMembers != null
    val canSetDefault = !wallet.isActive && !wallet.isArchived
    val hasMenuActions = canEdit || canShowMembers || canPayCard || canAdjustBalance || canSetDefault
    var menuExpanded by remember { mutableStateOf(false) }

    val cardBorder = if (wallet.isActive) {
        BorderStroke(1.5.dp, AppTheme.colors.sand.readableOn(cardSurface, CONTROL_ICON_CONTRAST))
    } else {
        BorderStroke(0.5.dp, AppTheme.colors.hairline)
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .iosCardShadow(shape = AppTheme.shapes.corner20, elevated = false)
            .clip(AppTheme.shapes.corner20)
            .clickable(
                role = Role.Button,
                onClickLabel = stringResource(R.string.assets_view_transactions),
                onClick = onClick,
            ),
        shape = AppTheme.shapes.corner20,
        colors = CardDefaults.cardColors(containerColor = cardSurface),
        border = cardBorder,
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AppTheme.dimensions.spaceLarge, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(AppTheme.shapes.corner16)
                        .background(iconFill),
                    contentAlignment = Alignment.Center,
                ) {
                    WalletAppIcon(
                        wallet = wallet,
                        modifier = Modifier,
                        iconSize = 24.dp,
                        tint = colorValue.readableOn(iconFill, CONTROL_ICON_CONTRAST),
                        contentDescription = null,
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = wallet.name,
                            style = AppTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = AppTheme.colors.textPrimary.readableOn(cardSurface),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (wallet.isActive) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(AppTheme.colors.sand.readableOn(cardSurface, CONTROL_ICON_CONTRAST)),
                            )
                        }
                        if (wallet.isShared) {
                            RoleBadge(role = wallet.sharedRole ?: SharedWalletRole.VIEWER)
                        }
                    }

                    Text(
                        text = primaryBalanceText,
                        style = AppTheme.typography.amountCard,
                        color = (if (item.balance.amountInCents < 0L) AppTheme.colors.error else AppTheme.colors.textPrimary).readableOn(cardSurface),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(
                                R.string.assets_type_currency_format,
                                typeLabel,
                                wallet.currencyCode.uppercase(Locale.ROOT),
                            ),
                            style = AppTheme.typography.bodySmall,
                            color = AppTheme.colors.textSecondary.readableOn(cardSurface),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (isForeign) {
                            Text(
                                text = stringResource(
                                    R.string.assets_approx_vnd_format,
                                    MoneyFormatter.format(item.convertedBalanceVnd),
                                ),
                                style = AppTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                color = AppTheme.colors.textMuted.readableOn(cardSurface),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                if (hasMenuActions) {
                    Box {
                        IconButton(
                            onClick = { menuExpanded = true },
                            modifier = Modifier.size(AppTheme.dimensions.minTouchTarget),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.MoreVert,
                                contentDescription = stringResource(R.string.cd_wallet_actions_more, wallet.name),
                                tint = AppTheme.colors.textSecondary.readableOn(cardSurface, CONTROL_ICON_CONTRAST),
                            )
                        }
                        WalletOverflowMenu(
                            expanded = menuExpanded,
                            onDismiss = { menuExpanded = false },
                            canEdit = canEdit,
                            canShowMembers = canShowMembers,
                            canPayCard = canPayCard,
                            canAdjustBalance = canAdjustBalance,
                            canSetDefault = canSetDefault,
                            onEdit = onEdit,
                            onManageMembers = onManageMembers,
                            onPayCard = onPayCard,
                            onAdjustBalance = onAdjustBalance,
                            onSetDefault = {
                                performHaptic(HapticFeedbackType.TextHandleMove)
                                onSetDefault()
                            },
                        )
                    }
                }
            }

            WalletCardCompactFooter(
                item = item,
                isForeign = isForeign,
            )
        }
    }
}

@Composable
private fun WalletOverflowMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    canEdit: Boolean,
    canShowMembers: Boolean,
    canPayCard: Boolean,
    canAdjustBalance: Boolean,
    canSetDefault: Boolean,
    onEdit: () -> Unit,
    onManageMembers: (() -> Unit)?,
    onPayCard: (() -> Unit)?,
    onAdjustBalance: (() -> Unit)?,
    onSetDefault: () -> Unit,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
    ) {
        if (canEdit) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.action_edit_wallet)) },
                onClick = {
                    onDismiss()
                    onEdit()
                },
            )
        }
        if (canShowMembers && onManageMembers != null) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.shared_wallet_members_action)) },
                onClick = {
                    onDismiss()
                    onManageMembers()
                },
            )
        }
        if (canPayCard && onPayCard != null) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.assets_card_action_pay_card)) },
                onClick = {
                    onDismiss()
                    onPayCard()
                },
            )
        }
        if (canAdjustBalance && onAdjustBalance != null) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.assets_card_action_adjust_balance)) },
                onClick = {
                    onDismiss()
                    onAdjustBalance()
                },
            )
        }
        if (canSetDefault) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.set_as_active_wallet)) },
                onClick = {
                    onDismiss()
                    onSetDefault()
                },
            )
        }
    }
}

@Composable
private fun WalletCardCompactFooter(
    item: WalletAssetItem,
    isForeign: Boolean,
) {
    val wallet = item.wallet
    val targetAmount = wallet.targetAmount
    val hasGoal = wallet.purpose.supportsGoalTarget && targetAmount != null && targetAmount.amountInCents > 0L
    val hasCreditLimit = wallet.type.isCreditCardOrLine &&
        wallet.creditLimit != null &&
        wallet.creditLimit.amountInCents > 0L
    val isNegative = item.balance.amountInCents < 0L
    if (!isNegative && !hasGoal && !hasCreditLimit) return

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (isNegative) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.WarningAmber,
                    contentDescription = null,
                    tint = AppTheme.colors.error,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text = if (wallet.isAsset) {
                        stringResource(R.string.assets_overdraft_warning)
                    } else {
                        stringResource(R.string.asset_negative_balance_badge)
                    },
                    style = AppTheme.typography.labelSmall,
                    color = AppTheme.colors.error,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (hasGoal) {
            val goalAmount = requireNotNull(targetAmount)
            val ratio = (item.balance.amountInCents.toFloat() / goalAmount.amountInCents.toFloat())
                .coerceIn(0f, 1f)
            val pctInt = (ratio * 100f).roundToInt()
            val formattedCurrent = if (isForeign) {
                CurrencyConverter.formatForeignAmount(item.balance.amountInCents, wallet.currencyCode)
            } else {
                MoneyFormatter.format(item.balance)
            }
            val formattedTarget = if (isForeign) {
                CurrencyConverter.formatForeignAmount(goalAmount.amountInCents, wallet.currencyCode)
            } else {
                MoneyFormatter.format(goalAmount)
            }
            Text(
                text = stringResource(
                    R.string.wallet_goal_progress_format,
                    formattedCurrent,
                    formattedTarget,
                    pctInt,
                ),
                style = AppTheme.typography.labelSmall,
                color = AppTheme.colors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            LinearProgressIndicator(
                progress = { ratio },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(AppTheme.shapes.capsule),
                color = AppTheme.colors.sand,
                trackColor = AppTheme.colors.surfaceSunken,
            )
        }

        if (hasCreditLimit) {
            val limit = requireNotNull(wallet.creditLimit)
            val usedDebt = if (item.balance.amountInCents < 0L) -item.balance.amountInCents else 0L
            val available = maxOf(0L, limit.amountInCents - usedDebt)
            Text(
                text = stringResource(
                    R.string.assets_credit_available_format,
                    CurrencyConverter.formatForeignAmount(available, wallet.currencyCode),
                ),
                style = AppTheme.typography.labelSmall,
                color = AppTheme.colors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
