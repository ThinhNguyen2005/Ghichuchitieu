package com.notepay.feature.home

import androidx.compose.runtime.Immutable
import com.notepay.domain.analytics.SmartTipItem
import com.notepay.domain.money.Money
import com.notepay.domain.model.Transaction
import com.notepay.data.local.LedgerAuthority
import com.notepay.domain.model.Wallet
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

enum class HomeBackgroundPreset(val id: String) {
    WARM_SILK("warm_silk"),
    OCEAN_MIST("ocean_mist"),
    SAGE_MORNING("sage_morning"),
    SUNSET_BLOOM("sunset_bloom"),
    AURORA_LAVENDER("aurora_lavender"),
    MINIMAL_CANVAS("minimal_canvas"),
    CUSTOM("custom"),
    ;

    companion object {
        fun fromId(id: String?): HomeBackgroundPreset =
            entries.firstOrNull { it.id == id } ?: WARM_SILK
    }
}

@Immutable
data class WalletSummary(
    val wallet: Wallet,
    val balance: Money,
    val monthlyIncome: Money,
    val monthlyExpense: Money,
)

@Immutable
data class BudgetProjection(
    val dailyAverage: Money = Money.ZERO,
    val projectedSpend: Money = Money.ZERO,
    val isProjectedToExceed: Boolean = false,
    val exhaustionDateLabel: String? = null,
    val safeDailyLimit: Money = Money.ZERO,
    val spentPercentage: Float = 0f,
    val spentThisWallet: Money = Money.ZERO,
)

@Immutable
data class HomeUiState(
    val selectedWalletId: Long? = null,
    val activeWallet: Wallet? = null,
    val wallets: ImmutableList<Wallet> = persistentListOf(),
    val walletsSummary: ImmutableList<WalletSummary> = persistentListOf(),
    val currentBalance: Money = Money.ZERO,
    val monthlyIncome: Money = Money.ZERO,
    val monthlyExpense: Money = Money.ZERO,
    val recentTransactions: ImmutableList<Transaction> = persistentListOf(),
    val monthLabel: String = "",
    val selectedMonth: Int = 1,
    val selectedYear: Int = 2026,
    val isLoading: Boolean = true,
    val budgetProjection: BudgetProjection? = null,
    val dueRemindersCount: Int = 0,
    val streakDays: Int = 0,
    val isSmartInsightsDismissed: Boolean = false,
    val smartTips: ImmutableList<SmartTipItem> = persistentListOf(),
    val activeSmartTipIndex: Int = 0,
    val backgroundPreset: HomeBackgroundPreset = HomeBackgroundPreset.WARM_SILK,
    val customBackgroundPath: String? = null,
    val backgroundBlurEnabled: Boolean = false,
    val isBalanceHidden: Boolean = false,
    val currentUserId: String? = null,
    val ledgerPermit: LedgerAuthority.Permit? = null,
) {
    val activeSmartTip: SmartTipItem?
        get() = smartTips.getOrNull(activeSmartTipIndex)

    val selectedWalletSummary: WalletSummary?
        get() = walletsSummary.find { it.wallet.id == selectedWalletId }

    val isBudgetExceeded: Boolean
        get() {
            val limit = selectedWalletSummary?.wallet?.budgetLimit ?: return false
            val spent = budgetProjection?.spentThisWallet?.amountInCents ?: monthlyExpense.amountInCents
            return spent > limit.amountInCents
        }
}
