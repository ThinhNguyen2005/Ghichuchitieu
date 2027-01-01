package com.notepay.feature.billsplit.main

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.CallReceived
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.notepay.R
import com.notepay.core.designsystem.component.feedback.EmptyStateWithAction
import com.notepay.core.designsystem.component.surface.AppSurfaceCard
import com.notepay.core.designsystem.formatter.MoneyFormatter
import com.notepay.core.designsystem.formatter.PresentationDateFormatter
import com.notepay.core.designsystem.theme.AppTheme
import com.notepay.core.designsystem.theme.HomeHeroCardDarkBottom
import com.notepay.core.designsystem.theme.HomeHeroCardDarkRim
import com.notepay.core.designsystem.theme.HomeHeroCardDarkTop
import com.notepay.core.designsystem.theme.HomeHeroCardLightBottom
import com.notepay.core.designsystem.theme.HomeHeroCardLightRim
import com.notepay.core.designsystem.theme.HomeHeroCardLightTop
import com.notepay.domain.money.Money

@Composable
internal fun BillSplitHeader(
    title: String,
    showPaidHistory: Boolean,
    onBackClick: () -> Unit,
    onToggleHistory: () -> Unit,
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
        AppSurfaceCard(
            onClick = onBackClick,
            shape = CircleShape,
            containerColor = pillColor,
            modifier = Modifier.size(48.dp),
        ) {
            Box(modifier = Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = stringResource(R.string.billsplit_cd_back),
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

        if (!showPaidHistory) {
            AppSurfaceCard(
                onClick = onToggleHistory,
                shape = CircleShape,
                containerColor = pillColor,
                modifier = Modifier.size(48.dp),
            ) {
                Box(modifier = Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.History,
                        contentDescription = stringResource(R.string.billsplit_cd_history),
                        tint = AppTheme.colors.textPrimary,
                    )
                }
            }
        }
    }
}

@Composable
internal fun PaidHistoryContent(
    paidSplits: List<BillSplitItemState>,
    emptyTitle: String,
    bottomPadding: Dp,
    onDebtorClick: (String) -> Unit,
    onDelete: (BillSplitItemState) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (paidSplits.isEmpty()) {
        Box(
            modifier = modifier
                .padding(horizontal = 24.dp)
                .padding(bottom = bottomPadding),
            contentAlignment = Alignment.Center,
        ) {
            EmptyStateWithAction(
                title = emptyTitle,
                icon = Icons.Rounded.CheckCircle,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        return
    }

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(
            start = 16.dp,
            top = 8.dp,
            end = 16.dp,
            bottom = bottomPadding,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text(
                text = pluralStringResource(
                    R.plurals.billsplit_split_completed_count,
                    paidSplits.size,
                    paidSplits.size,
                ),
                style = MaterialTheme.typography.labelLarge,
                color = AppTheme.colors.textSecondary,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }

        items(paidSplits, key = { it.split.id }) { item ->
            PaidBillSplitRow(
                itemState = item,
                onClick = { onDebtorClick(item.split.debtorName) },
                onDelete = { onDelete(item) },
            )
        }
    }
}

@Composable
internal fun BillSplitOverview(
    totalAmountCents: Long,
    debtorCount: Int,
    splitCount: Int,
    hasQrConfigured: Boolean,
    receiveAccountLabel: String?,
    onChangeReceiveAccount: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val isLight = AppTheme.colors.isLight
    val cardShape = AppTheme.shapes.corner28
    val heroGradient = remember(isLight) {
        val top = if (isLight) HomeHeroCardLightTop else HomeHeroCardDarkTop
        val bottom = if (isLight) HomeHeroCardLightBottom else HomeHeroCardDarkBottom
        Brush.verticalGradient(listOf(top, bottom))
    }
    val rimColor = if (isLight) HomeHeroCardLightRim else HomeHeroCardDarkRim
    val stackTiles = LocalDensity.current.fontScale >= 1.45f

    AppSurfaceCard(
        modifier = modifier.fillMaxWidth(),
        shape = cardShape,
        containerColor = Color.Transparent,
        border = BorderStroke(1.dp, rimColor),
        elevated = true,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(heroGradient)
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(AppTheme.colors.primary.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.CallReceived,
                        contentDescription = null,
                        tint = AppTheme.colors.primary,
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.billsplit_total_to_receive),
                        style = AppTheme.typography.labelLarge,
                        color = AppTheme.colors.textSecondary,
                    )
                    Text(
                        text = MoneyFormatter.format(Money(totalAmountCents)),
                        style = AppTheme.typography.amountHero.copy(fontFeatureSettings = "tnum"),
                        color = AppTheme.colors.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            val peopleText = pluralStringResource(R.plurals.billsplit_debtor_count, debtorCount, debtorCount)
            val splitsText = pluralStringResource(R.plurals.billsplit_split_to_reconcile_count, splitCount, splitCount)
            if (stackTiles) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    HeroStatChip(text = peopleText, modifier = Modifier.fillMaxWidth())
                    HeroStatChip(text = splitsText, modifier = Modifier.fillMaxWidth())
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HeroStatChip(text = peopleText, modifier = Modifier.weight(1f))
                    HeroStatChip(text = splitsText, modifier = Modifier.weight(1f))
                }
            }

            AppSurfaceCard(
                shape = AppTheme.shapes.corner16,
                containerColor = AppTheme.colors.surfaceSunken,
                useShadow = false,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.QrCode2,
                        contentDescription = null,
                        tint = if (hasQrConfigured) AppTheme.colors.success else AppTheme.colors.warning,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = if (hasQrConfigured && receiveAccountLabel != null) {
                            stringResource(R.string.billsplit_vietqr_ready_format, receiveAccountLabel)
                        } else {
                            stringResource(R.string.billsplit_vietqr_not_ready)
                        },
                        style = AppTheme.typography.bodySmall,
                        color = AppTheme.colors.textPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (onChangeReceiveAccount != null) {
                        Surface(
                            onClick = onChangeReceiveAccount,
                            shape = AppTheme.shapes.capsule,
                            color = if (hasQrConfigured) AppTheme.colors.surface else AppTheme.colors.sand,
                            border = BorderStroke(0.5.dp, AppTheme.colors.hairline),
                            modifier = Modifier.defaultMinSize(minHeight = 40.dp),
                        ) {
                            Box(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = stringResource(
                                        if (hasQrConfigured) R.string.billsplit_change_receive_account
                                        else R.string.billsplit_setup_vietqr_short,
                                    ),
                                    style = AppTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = if (hasQrConfigured) AppTheme.colors.textPrimary else AppTheme.colors.onSand,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HeroStatChip(
    text: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = AppTheme.shapes.corner12,
        color = AppTheme.colors.surfaceSunken,
    ) {
        Text(
            text = text,
            style = AppTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
            fontWeight = FontWeight.SemiBold,
            color = AppTheme.colors.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
}

@Composable
internal fun useAdaptiveBillSplitActions(): Boolean =
    LocalDensity.current.fontScale >= 1.45f || LocalConfiguration.current.screenWidthDp <= 360

private data class DebtorGroupLabels(val name: String, val count: String, val amount: String)

@Composable
internal fun DebtorGroupRow(
    debtorName: String,
    totalAmountCents: Long,
    splitCount: Int,
    hasQrConfigured: Boolean,
    onClick: () -> Unit,
    onShare: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val labels = DebtorGroupLabels(
        name = debtorName,
        count = pluralStringResource(R.plurals.bill_split_total_count, splitCount, splitCount),
        amount = MoneyFormatter.format(Money(totalAmountCents)),
    )
    val stacked = useAdaptiveBillSplitActions()
    if (stacked) {
        // A large-font debtor card needs the full row width. The independent
        // QR target must not squeeze the name, count or financial amount.
        Column(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            DebtorGroupCard(labels, stacked = true, onClick = onClick, modifier = Modifier.fillMaxWidth())
            DebtorQrAction(hasQrConfigured, onShare, Modifier.align(Alignment.End))
        }
    } else {
        Row(
            modifier = modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            DebtorGroupCard(labels, stacked = false, onClick = onClick, modifier = Modifier.weight(1f))
            DebtorQrAction(hasQrConfigured, onShare)
        }
    }
}

@Composable
private fun DebtorGroupCard(
    labels: DebtorGroupLabels,
    stacked: Boolean,
    onClick: () -> Unit,
    modifier: Modifier,
) {
    AppSurfaceCard(
        onClick = onClick,
        modifier = modifier,
        shape = AppTheme.shapes.corner20,
        containerColor = AppTheme.colors.surface,
    ) {
        if (stacked) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    DebtorGroupAvatar(labels.name)
                    DebtorGroupIdentity(labels, stacked = true, modifier = Modifier.weight(1f))
                }
                DebtorGroupAmount(labels.amount, stacked = true)
            }
        } else {
            // Preserve the original horizontal layout and visual hierarchy
            // when there is sufficient width and normal system text size.
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                DebtorGroupAvatar(labels.name)
                DebtorGroupIdentity(labels, stacked = false, modifier = Modifier.weight(1f))
                DebtorGroupAmount(labels.amount, stacked = false)
            }
        }
    }
}

@Composable
private fun DebtorGroupAvatar(name: String) {
    val initial = name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(CircleShape)
            .background(AppTheme.colors.primary.copy(alpha = 0.14f)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = initial,
            style = AppTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = AppTheme.colors.primary,
        )
    }
}

@Composable
private fun DebtorGroupIdentity(labels: DebtorGroupLabels, stacked: Boolean, modifier: Modifier) {
    Column(modifier = modifier) {
        Text(
            text = labels.name,
            style = AppTheme.typography.bodyLarge,
            fontWeight = FontWeight.SemiBold,
            color = AppTheme.colors.textPrimary,
            maxLines = if (stacked) Int.MAX_VALUE else 1,
            overflow = if (stacked) TextOverflow.Clip else TextOverflow.Ellipsis,
        )
        Text(
            text = labels.count,
            style = AppTheme.typography.bodySmall,
            color = AppTheme.colors.textSecondary,
        )
    }
}

@Composable
private fun DebtorGroupAmount(amount: String, stacked: Boolean) {
    Row(
        modifier = if (stacked) Modifier.fillMaxWidth() else Modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = amount,
            modifier = if (stacked) Modifier.weight(1f) else Modifier,
            style = AppTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
            fontWeight = FontWeight.Bold,
            color = AppTheme.colors.primary,
        )
        Icon(
            imageVector = Icons.Rounded.ChevronRight,
            contentDescription = null,
            tint = AppTheme.colors.textMuted,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun DebtorQrAction(
    hasQrConfigured: Boolean,
    onShare: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AppSurfaceCard(
        onClick = onShare,
        shape = AppTheme.shapes.corner16,
        containerColor = if (hasQrConfigured) AppTheme.colors.ink else AppTheme.colors.surface,
        border = if (hasQrConfigured) null else BorderStroke(0.5.dp, AppTheme.colors.hairline),
        modifier = modifier.size(52.dp),
    ) {
        Box(modifier = Modifier.size(52.dp), contentAlignment = Alignment.Center) {
            Icon(
                imageVector = if (hasQrConfigured) Icons.Rounded.Share else Icons.Rounded.QrCode2,
                contentDescription = stringResource(
                    if (hasQrConfigured) R.string.billsplit_share_qr_image else R.string.billsplit_setup_vietqr_short,
                ),
                tint = if (hasQrConfigured) AppTheme.colors.onInk else AppTheme.colors.primary,
                modifier = Modifier.size(22.dp),
            )
        }
    }
}

@Composable
private fun PaidBillSplitRow(
    itemState: BillSplitItemState,
    onClick: () -> Unit,
    onDelete: () -> Unit,
) {
    val split = itemState.split
    val note = itemState.parentTransaction?.note ?: stringResource(R.string.billsplit_default_note)

    AppSurfaceCard(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        containerColor = AppTheme.colors.surface,
        shape = AppTheme.shapes.corner16,
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(AppTheme.colors.success.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = null,
                    tint = AppTheme.colors.success,
                    modifier = Modifier.size(22.dp),
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.billsplit_paid_by_format, split.debtorName),
                    style = AppTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    color = AppTheme.colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = stringResource(
                        R.string.billsplit_paid_note_format,
                        note,
                        PresentationDateFormatter.formatDayMonth(split.paidAt),
                    ),
                    style = AppTheme.typography.bodySmall,
                    color = AppTheme.colors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = MoneyFormatter.format(split.amount),
                    style = AppTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                    fontWeight = FontWeight.Bold,
                    color = AppTheme.colors.success,
                    maxLines = 1,
                )
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Delete,
                        contentDescription = stringResource(R.string.billsplit_delete_paid_format, split.debtorName),
                        tint = AppTheme.colors.error,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}
