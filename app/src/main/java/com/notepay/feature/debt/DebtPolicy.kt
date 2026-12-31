package com.notepay.feature.debt

import android.content.Context
import com.notepay.R
import com.notepay.domain.model.DebtRecoveryReadOnlyException
import com.notepay.domain.model.SharedDebtUnsupportedException
import com.notepay.domain.model.SyncStatus
import com.notepay.domain.model.Wallet

internal fun Wallet.isPersonalDebtWallet(): Boolean =
    !isShared && remoteId == null && sharedRole == null && syncStatus == SyncStatus.LOCAL_ONLY

internal fun Context.debtPolicyMessage(error: Throwable, fallback: Int): String = getString(
    when (error) {
        is SharedDebtUnsupportedException -> R.string.debt_local_only_explanation
        is DebtRecoveryReadOnlyException -> R.string.debt_recovery_explanation
        else -> fallback
    },
)
