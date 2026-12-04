package com.notepay.data.backup

import com.notepay.data.local.entity.BillSplitEntity
import com.notepay.data.local.entity.DebtEntity
import com.notepay.data.local.entity.DebtPaymentEntity
import com.notepay.data.local.entity.SubscriptionEntity
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity

/** Cấu trúc JSON backup — versioned, dễ mở rộng */
data class BackupPackage(
    val version: Int = BACKUP_VERSION,
    val exportedAt: String,
    val data: BackupData,
)

data class BackupData(
    val wallets: List<WalletEntity>,
    val transactions: List<TransactionEntity>,
    val billSplits: List<BillSplitEntity>,
    val subscriptions: List<SubscriptionEntity>,
    val debts: List<DebtEntity> = emptyList(),
    val debtPayments: List<DebtPaymentEntity> = emptyList(),
    val customCategories: List<CustomCategoryDto>,
    val preferences: BackupPreferences,
)

data class CustomCategoryDto(
    val id: String,
    val displayName: String,
    val colorArgb: Long,
    val iconId: String,
    val isIncome: Boolean,
)

data class BackupPreferences(
    val themeColor: String,
    val themeCustomColor: String,
    val monthlyBudgetCents: Long = 0L,
    val autoCaptureEnabled: Boolean = false,
    val enabledPackages: Set<String> = emptySet(),
    val customBankApps: Set<String> = emptySet(),
    val categoryHabits: Map<String, Int> = emptyMap(),
)

const val BACKUP_VERSION = 2
